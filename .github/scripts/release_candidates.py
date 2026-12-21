"""Один явный запрос владельца: три обычных кандидата одного main, без выбора канала."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from urllib.parse import quote

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'server'))
from sonar import builds, update_keys, update_signing

REPO = "folzy1092/Sonar"
PLATFORMS = ("windows", "ios", "android")
ACTIVE_RUN_STATES = ("requested", "queued", "pending", "waiting", "in_progress")
RUN_CONCLUSIONS = ("success", "failure", "cancelled", "skipped", "timed_out", "action_required",
                   "neutral", "stale", "startup_failure")
# GitHub уже вернул ID dispatch, а поля /runs/{id} еще могут быть предварительными.
INITIAL_METADATA_DELAYS = (1, 2, 4, 8)
INITIAL_METADATA_WINDOW = 20


class IncompleteCandidateError(ValueError):
    def __init__(self, tag):
        self.tag = tag
        super().__init__(f"{tag}: уже созданный кандидат не подтверждён; файлы не менялись")


class PendingRunMetadataError(ValueError):
    def __init__(self, link):
        self.link = link
        super().__init__(f"{link}: ещё не подтверждены метаданные запуска; новый запрос не отправлялся")


def command(*args):
    return subprocess.check_output(args, cwd=ROOT, timeout=90).decode().strip()


def api(path, data=None, *, binary=False):
    args = ["gh", "api", "-H", "X-GitHub-Api-Version: 2022-11-28"]
    if binary:
        args += ["-H", "Accept: application/octet-stream"]
    if data is not None:
        args += ["--method", "POST", "--input", "-"]
    result = subprocess.run([*args, f"repos/{REPO}/{path}"], cwd=ROOT, check=True, capture_output=True,
                            input=json.dumps(data).encode() if data is not None else None, timeout=90)
    if binary:
        return result.stdout.decode("ascii").strip()
    return json.loads(result.stdout) if result.stdout.strip() else {}


def verify_candidate(platform, tag, sha, keys):
    # Используем тот же фильтр входящих и тот же верификатор, что и при выборе в боте.
    rel = api("releases/tags/" + quote(tag, safe=""))
    if not rel.get("prerelease") or not builds.inbox_eligible(rel, tag):
        raise ValueError(f"{tag}: не подходит для обычного списка сборок")
    ref = api("git/ref/tags/" + quote(tag, safe=""))["object"]
    # Скрипты создают легковесные теги; принимаем также обычный аннотированный тег.
    if ref["type"] == "tag":
        ref = api("git/tags/" + ref["sha"])["object"]
    if ref["type"] != "commit" or ref["sha"] != sha:
        raise ValueError(f"{tag}: не тот коммит")
    assets = {a["name"]: a for a in rel["assets"] if a["state"] == "uploaded"}
    signed = assets["sonar-artifact.jws"]
    if not 0 < signed["size"] <= update_signing.MAX_JWS_LENGTH + 1:
        raise ValueError(f"{tag}: неверный размер подписи")
    meta = update_signing.verify_artifact(api(f'releases/assets/{int(signed["id"])}', binary=True), keys)
    package = assets[builds.FILES[platform]]
    if not 0 < package["size"] <= builds.MAX_BYTES:
        raise ValueError(f"{tag}: размер пакета превышает лимит бота")
    expected = (platform, tag, package["size"], package["digest"])
    if (meta["platform"], meta["id"], meta["size"], "sha256:" + meta["sha256"]) != expected:
        raise ValueError(f"{tag}: подпись не соответствует пакету")
    if platform == "windows":
        # Путь автообновления использует оригинал рядом с его Tauri .sig, а не только копию.
        paired = [assets[n[:-4]] for n, sig in assets.items() if n.endswith("-setup.exe.sig")
                  and sig["size"] > 0 and n[:-4] in assets]
        if len(paired) != 1 or paired[0].get("digest") != package["digest"]:
            raise ValueError(f"{tag}: нет пары установщика и подписи Tauri")
    return tag


def repository_name(run, field):
    repo = run.get(field)
    return repo.get("full_name") if isinstance(repo, dict) else None


def identity(platform, sha, run):
    return (run.get("event") == "workflow_dispatch" and run.get("head_branch") == "main"
            and run.get("head_sha") == sha and run.get("path") == f".github/workflows/{platform}.yml"
            and run.get("display_title") == f"Sonar candidate {sha}"
            and repository_name(run, "repository") == REPO and repository_name(run, "head_repository") == REPO)


def positive_int(value):
    return type(value) is int and value > 0


def confirmed_run(platform, sha, run_id, run):
    return (isinstance(run, dict) and run.get("id") == run_id and positive_int(run.get("id"))
            and identity(platform, sha, run) and run.get("status") in (*ACTIVE_RUN_STATES, "completed")
            and positive_int(run.get("run_attempt")) and positive_int(run.get("run_number"))
            and (run["status"] != "completed" or run.get("conclusion") in RUN_CONCLUSIONS))


def provisional_run(platform, run_id, run):
    # Неопределенный SHA/заголовок допустимо только перепроверить, пока запуск новый и еще не закончен.
    if not isinstance(run, dict) or run.get("status") not in (*ACTIVE_RUN_STATES, None, ""):
        return False
    if run.get("id") is not None and (not positive_int(run["id"]) or run["id"] != run_id):
        return False
    anchors = {"event": "workflow_dispatch", "head_branch": "main", "path": f".github/workflows/{platform}.yml"}
    if any(run.get(key) not in (None, "", expected) for key, expected in anchors.items()):
        return False
    for field in ("repository", "head_repository"):
        repo = run.get(field)
        if repo is not None and (not isinstance(repo, dict) or repo.get("full_name") not in (None, "", REPO)):
            return False
    return True


def prepare(platform, sha, tags, keys, mobile_build, win_version):
    for tag in tags:
        matches = (re.fullmatch(rf"windows-v{re.escape(win_version)}\+[0-9]+", tag)
                   if platform == "windows" else tag == f"{platform}-build-{mobile_build}")
        if matches and builds.TAG_RE.fullmatch(tag):
            try:
                return verify_candidate(platform, tag, sha, keys)
            except (KeyError, ValueError, subprocess.SubprocessError) as error:
                # После частичного создания GitHub Release тег уже может остаться.
                # Не перезаписываем опубликованные байты и не создаём соседний номер.
                raise IncompleteCandidateError(tag) from error

    # Узнаём точный активный/завершённый запрос. Не выбираем «самый свежий» посторонний CI.
    base = f"actions/workflows/{platform}.yml"
    runs = api(f"{base}/runs?branch=main&event=workflow_dispatch&head_sha={sha}&per_page=100")
    if runs["total_count"] > 100:
        raise ValueError("Слишком много запусков одного коммита: требуется сверка")
    found = [run for run in runs["workflow_runs"] if identity(platform, sha, run)]
    if len(found) > 1:
        raise ValueError(f"{platform}: найдено несколько кандидатов одного коммита")
    attempt = 1
    metadata_delays = iter(())
    metadata_until = 0.0
    if found:
        run = found[0]
        run_id = run.get("id")
        if not confirmed_run(platform, sha, run_id, run):
            raise ValueError(f"{platform}: метаданные не соответствуют ожидаемому запуску кандидата")
        if run["status"] == "completed" and run["conclusion"] != "success":
            attempt = run["run_attempt"] + 1
            api(f"actions/runs/{run_id}/rerun", {})  # тот же SHA и номер Windows
    else:
        if api("git/ref/heads/main")["object"]["sha"] != sha:
            raise ValueError("main изменился до запуска; новый SHA не подставлен")
        # Никогда не повторяем POST автоматически после сетевой ошибки.
        args = {"publish": "true", "announce": "false", "refresh_latest": "false", "expected_sha": sha}
        response = api(f"{base}/dispatches", {"ref": "main", "inputs": args, "return_run_details": True})
        run_id = response.get("workflow_run_id")
        if not positive_int(run_id):
            raise ValueError(f"{platform}: GitHub не вернул ID запуска; повторный запрос не отправлялся")
        metadata_delays = iter(INITIAL_METADATA_DELAYS)
        metadata_until = time.monotonic() + INITIAL_METADATA_WINDOW
    link = f"https://github.com/{REPO}/actions/runs/{run_id}"
    print(f"{platform}: {link}", flush=True)
    until = time.monotonic() + 105 * 60
    waiting_for_metadata = not found
    while time.monotonic() < until:
        run = api(f"actions/runs/{run_id}")
        if not confirmed_run(platform, sha, run_id, run):
            if not waiting_for_metadata or not provisional_run(platform, run_id, run):
                raise ValueError(f"{link}: метаданные не соответствуют ожидаемому запуску кандидата")
            delay = next(metadata_delays, None)
            if delay is None or time.monotonic() + delay >= metadata_until:
                raise PendingRunMetadataError(link)
            time.sleep(delay)  # Повторяется только GET того же ID, не dispatch.
            continue
        waiting_for_metadata = False
        if run["status"] == "completed" and run["run_attempt"] >= attempt:
            if run["conclusion"] != "success":
                raise ValueError(f'{link}: {run["conclusion"]}')
            tag = (f'windows-v{win_version}+{run["run_number"]}' if platform == "windows"
                   else f"{platform}-build-{mobile_build}")
            return verify_candidate(platform, tag, sha, keys)
        time.sleep(20)
    raise TimeoutError(f"{link}: ожидание не завершилось")


def main():
    sha = os.environ["GITHUB_SHA"]
    if (os.environ["GITHUB_REPOSITORY"] != REPO or os.environ["GITHUB_REF"] != "refs/heads/main"
            or not re.fullmatch("[0-9a-f]{40}", sha) or command("git", "rev-parse", "HEAD") != sha):
        raise ValueError("Требуется исходный main и точный SHA запуска")
    keys = update_keys.artifact_keys()
    if not keys:
        raise ValueError("Не настроена SONAR_UPDATE_CI_PUBLIC_KEYS на уровне репозитория или организации (не окружения); запросы сборок не отправлены")
    tags = command("git", "tag", "--points-at", sha).splitlines()
    build = int(command("git", "rev-list", "--count", sha))
    version = json.loads((ROOT / "windows/src-tauri/tauri.conf.json").read_text())["version"]
    success = True
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary, ThreadPoolExecutor(max_workers=3) as pool:
        print(f"## Кандидаты Sonar · `{sha}`", file=summary)
        jobs = {pool.submit(prepare, p, sha, tags, keys, build, version): p for p in PLATFORMS}
        for job in as_completed(jobs):
            try:
                tag = job.result()
                message = f"[{tag}](https://github.com/{REPO}/releases/tag/{quote(tag, safe='')})"
            except IncompleteCandidateError as error:
                success = False
                tag_url = quote(error.tag, safe="")
                message = (f"[{error.tag}](https://github.com/{REPO}/releases/tag/{tag_url}) уже есть, но не подтвержден. "
                           "Проверь пакет; если он неполный, нужен новый комплект с нового SHA.")
                print(f"{jobs[job]}: {error}", file=sys.stderr)
            except PendingRunMetadataError as error:
                success = False
                message = (f"[запуск]({error.link}) ещё не подтвержден GitHub. "
                           "Сборка может продолжаться; повторный запрос не отправлялся.")
                print(f"{jobs[job]}: {error}", file=sys.stderr)
            except Exception as error:
                success = False
                # Не выводить тело запросов, содержимое файлов или окружение.
                message = f"не подтвержден ({type(error).__name__})"
                print(f"{jobs[job]}: {error}", file=sys.stderr)
            print(f"- {jobs[job]}: {message}", file=summary, flush=True)
    return 0 if success else 1


if __name__ == "__main__":
    sys.exit(main())
