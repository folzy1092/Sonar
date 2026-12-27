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
RUN_READ_WINDOW = 90  # позволяет уважить короткий Retry-After, не ждать часами
RUN_GET_TIMEOUT = 15


class IncompleteCandidateError(ValueError):
    def __init__(self, tag):
        self.tag = tag
        super().__init__(f"{tag}: уже созданный кандидат не подтверждён; файлы не менялись")


class PendingRunMetadataError(ValueError):
    def __init__(self, link, reason="предварительные метаданные"):
        self.link = link
        super().__init__(f"{link}: ещё не подтверждены метаданные запуска ({reason}); новый запрос не отправлялся")


def command(*args):
    return subprocess.check_output(args, cwd=ROOT, timeout=90).decode().strip()


class RunReadError(ValueError):
    """Только категория; не помещать в сообщения тело ответа, stderr или заголовки."""

    def __init__(self, status, wait=0):
        self.status, self.wait = status, wait
        super().__init__(f"GET запуска: HTTP {status}" if status else "GET запуска: временная ошибка сети")


def run_read_reply(raw):
    parts = re.split(rb"\r?\n\r?\n", raw or b"", maxsplit=1)
    lines = parts[0].splitlines()
    m = re.fullmatch(rb"HTTP/[0-9.]+ ([0-9]{3})(?: .*)?", lines[0]) if len(parts) == 2 and lines else None
    if not m:
        return None, 0, b""
    code = int(m[1])
    headers = {k.strip().lower(): v.strip() for line in lines[1:] for k, sep, v in [line.partition(b":")] if sep}
    wait = 0
    if code == 429 or 500 <= code < 600:
        retry = headers.get(b"retry-after")
        # Несовместимый или далекий срок означает «остановиться», не ранний повтор.
        if retry is not None:
            wait = int(retry) if re.fullmatch(rb"[0-9]{1,9}", retry) else RUN_READ_WINDOW
        elif code == 429:
            wait = 60
        if headers.get(b"x-ratelimit-remaining") == b"0":
            reset = headers.get(b"x-ratelimit-reset", b"")
            wait = max(wait, int(reset) - int(time.time()) if re.fullmatch(rb"[0-9]{1,12}", reset) else RUN_READ_WINDOW)
    return code, wait, parts[1]


def api(path, data=None, *, binary=False, timeout=90):
    args = ["gh", "api", "-H", "X-GitHub-Api-Version: 2022-11-28"]
    run_get = data is None and re.fullmatch(r"actions/runs/[1-9][0-9]*", path) is not None
    if run_get:
        args += ["--include"]
    if binary:
        args += ["-H", "Accept: application/octet-stream"]
    if data is not None:
        args += ["--method", "POST", "--input", "-"]
    try:
        result = subprocess.run([*args, f"repos/{REPO}/{path}"], cwd=ROOT, check=True, capture_output=True,
                                input=json.dumps(data).encode() if data is not None else None, timeout=timeout)
    except subprocess.CalledProcessError as error:
        if not run_get:
            raise
        code, wait, _ = run_read_reply(error.stdout)
        if code is not None:
            raise RunReadError(code, wait) from None
        # Не приравнивать ошибки авторизации, конфигурации и неизвестные сбои CLI к сетевым.
        message = (error.stderr or b"").lower()
        if b"http " in message:
            raise  # неоднозначный HTTP-ответ без строки статуса — не транспортный сбой
        if any(fragment in message for fragment in (b"error connecting to api.github.com", b"i/o timeout",
                b"connection reset by peer", b"temporary failure in name resolution", b"tls handshake timeout")):
            raise RunReadError(None) from None
        raise
    body = result.stdout
    if run_get:
        code, wait, body = run_read_reply(body)
        if code is None:
            raise ValueError("GET запуска: нет заголовка HTTP")
        if code != 200:
            raise RunReadError(code, wait)
    if binary:
        return body.decode("ascii").strip()
    return json.loads(body) if body.strip() else {}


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


def candidate_title(sha, require_build_access):
    return f"Sonar candidate {sha}" + (" (access)" if require_build_access else "")


def identity(platform, sha, run, require_build_access=False):
    return (run.get("event") == "workflow_dispatch" and run.get("head_branch") == "main"
            and run.get("head_sha") == sha and run.get("path") == f".github/workflows/{platform}.yml"
            and run.get("display_title") == candidate_title(sha, require_build_access)
            and repository_name(run, "repository") == REPO and repository_name(run, "head_repository") == REPO)


def positive_int(value):
    return type(value) is int and value > 0


def confirmed_run(platform, sha, run_id, run, require_build_access=False):
    return (isinstance(run, dict) and run.get("id") == run_id and positive_int(run.get("id"))
            and identity(platform, sha, run, require_build_access) and run.get("status") in (*ACTIVE_RUN_STATES, "completed")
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


def read_run(platform, sha, run_id, link, enforced, initial):
    # Один и тот же ID, только GET. Бюджет общий для ошибок транспорта и предварительных данных.
    start = time.monotonic()
    deadline = start + RUN_READ_WINDOW
    reason = "истекло время чтения"
    for delay in (*INITIAL_METADATA_DELAYS, None):
        left = deadline - time.monotonic()
        if left <= 0:
            break
        wait, reason = 0, "предварительные метаданные"
        try:
            run = api(f"actions/runs/{run_id}", timeout=min(RUN_GET_TIMEOUT, left))
        except subprocess.TimeoutExpired:
            reason = "таймаут GET"
        except RunReadError as error:
            status = error.status
            transient = status is None or status == 429 or (status == 404 and initial) or 500 <= status < 600
            if not transient:
                raise ValueError(f"{link}: {error}") from None
            reason, wait = str(error), error.wait
            if status == 404 and time.monotonic() - start + (delay or 0) >= INITIAL_METADATA_WINDOW:
                break
        else:
            if confirmed_run(platform, sha, run_id, run, enforced):
                return run
            if not initial or not provisional_run(platform, run_id, run):
                raise ValueError(f"{link}: метаданные не соответствуют ожидаемому запуску кандидата")
            if time.monotonic() - start + (delay or 0) >= INITIAL_METADATA_WINDOW:
                break
        if delay is None:
            break
        delay = max(wait, delay)
        if time.monotonic() + delay >= deadline:
            break
        print(f"{platform}: {reason}; GET того же запуска {run_id} через {delay} с", flush=True)
        time.sleep(delay)
    raise PendingRunMetadataError(link, reason)


class CandidateRunError(ValueError):
    def __init__(self, link, reason):
        self.report = f"[запуск]({link}) — {reason}"
        super().__init__(self.report)


def ios_failure(run_id, attempt):
    """Повтор безопасен только до начала выпуска и без ошибок запущенных шагов."""
    fallback = "сбой iOS, причину см. в заданиях запуска"
    try:
        page = api(f"actions/runs/{run_id}/attempts/{attempt}/jobs")
    except (subprocess.SubprocessError, ValueError):
        return fallback, None
    jobs = page.get("jobs") if isinstance(page, dict) else None
    if not isinstance(jobs, list) or not all(isinstance(j, dict) and isinstance(j.get("name"), str)
                                             and j.get("conclusion") for j in jobs):
        return fallback, None
    by_name = {job["name"]: job for job in jobs}
    if len(by_name) != len(jobs) or len(jobs) != page.get("total_count"):
        return fallback, None
    labels = {"translations": "проверка переводов", "build": "сборка IPA",
              "test": "тесты iOS", "release": "подготовка кандидата"}
    for name in labels:
        if by_name.get(name, {}).get("conclusion") in ("failure", "timed_out"):
            return f"не прошёл этап «{labels[name]}»", None
    if (by_name.keys() != labels.keys() or by_name["release"]["conclusion"] != "skipped"
            or by_name["translations"]["conclusion"] != "success"):
        return fallback, None
    waiting = []
    for name in ("build", "test"):
        job = by_name[name]
        if job["conclusion"] == "success":
            continue
        if (not positive_int(job.get("id")) or job["conclusion"] != "cancelled" or job.get("runner_id") != 0
                or job.get("runner_name") != "" or job.get("steps") != []):
            return fallback, None
        waiting.append(name)
    if not waiting:
        return fallback, None
    reason = "GitHub не выделил Mac — " + ", ".join(labels[name] for name in waiting)
    # Один свободный Mac получить проще, чем два. Сохраняем удачный тест или готовую IPA.
    if len(waiting) == 1:
        return reason, f"actions/jobs/{by_name[waiting[0]]['id']}/rerun"
    return reason, f"actions/runs/{run_id}/rerun"


def prepare(platform, sha, tags, keys, mobile_build, win_version, require_build_access=False):
    def package_tag(run):
        return (f'windows-v{win_version}+{run["run_number"]}' if platform == "windows"
                else f"{platform}-build-{mobile_build}")

    existing = [tag for tag in tags if builds.TAG_RE.fullmatch(tag) and
                (re.fullmatch(rf"windows-v{re.escape(win_version)}\+[0-9]+", tag)
                 if platform == "windows" else tag == f"{platform}-build-{mobile_build}")]
    if existing and not require_build_access:
        try:
            return verify_candidate(platform, existing[0], sha, keys)
        except (KeyError, ValueError, subprocess.SubprocessError) as error:
            # После частичного создания GitHub Release тег уже может остаться.
            # Не перезаписываем опубликованные байты и не создаём соседний номер.
            raise IncompleteCandidateError(existing[0]) from error

    # Узнаём точный активный/завершённый запрос. Не выбираем «самый свежий» посторонний CI.
    base = f"actions/workflows/{platform}.yml"
    runs = api(f"{base}/runs?branch=main&event=workflow_dispatch&head_sha={sha}&per_page=100")
    if runs["total_count"] > 100:
        raise ValueError("Слишком много запусков одного коммита: требуется сверка")
    found = [(run, mode) for run in runs["workflow_runs"] for mode in (False, True)
             if identity(platform, sha, run, mode)]
    if len(found) > 1:
        raise ValueError(f"{platform}: найдено несколько кандидатов одного коммита")
    attempt = 1
    enforced_run = require_build_access
    if found:
        run, enforced_run = found[0]
        run_id = run.get("id")
        if not confirmed_run(platform, sha, run_id, run, enforced_run):
            raise ValueError(f"{platform}: метаданные не соответствуют ожидаемому запуску кандидата")
        if require_build_access and not enforced_run:
            if existing:
                raise IncompleteCandidateError(existing[0])
            raise ValueError(f"{platform}: прежний явный запуск не перезапущен без проверки допуска; нужен новый SHA или явный запрос")
        if existing and (existing != [package_tag(run)] or
                         (run["status"] == "completed" and run["conclusion"] != "success")):
            raise IncompleteCandidateError(existing[0])
        if run["status"] == "completed" and run["conclusion"] != "success":
            attempt = run["run_attempt"] + 1
            api(f"actions/runs/{run_id}/rerun", {})  # тот же SHA и номер Windows
    else:
        if existing:
            # Без точного прогона с допуском не считаем старый явный пакет результатом автоматического запроса.
            raise IncompleteCandidateError(existing[0])
        if api("git/ref/heads/main")["object"]["sha"] != sha:
            raise ValueError("main изменился до запуска; новый SHA не подставлен")
        # Никогда не повторяем POST автоматически после сетевой ошибки.
        args = {"publish": "true", "announce": "false", "refresh_latest": "false", "expected_sha": sha}
        if require_build_access:
            args["require_build_access"] = "true"
        response = api(f"{base}/dispatches", {"ref": "main", "inputs": args, "return_run_details": True})
        run_id = response.get("workflow_run_id")
        if not positive_int(run_id):
            raise ValueError(f"{platform}: GitHub не вернул ID запуска; повторный запрос не отправлялся")
    link = f"https://github.com/{REPO}/actions/runs/{run_id}"
    print(f"{platform}: {link}", flush=True)
    until = time.monotonic() + 105 * 60
    waiting_for_metadata = not found
    run_number = found[0][0]["run_number"] if found else None
    while time.monotonic() < until:
        run = read_run(platform, sha, run_id, link, enforced_run, waiting_for_metadata)
        waiting_for_metadata = False
        if run_number is None:
            run_number = run["run_number"]
        elif run["run_number"] != run_number:
            raise ValueError(f"{link}: номер подтвержденного запуска изменился")
        if run["status"] == "completed" and run["run_attempt"] >= attempt:
            if run["conclusion"] != "success":
                reason = run["conclusion"]
                if platform == "ios" and reason == "failure":
                    reason, retry_path = ios_failure(run_id, run["run_attempt"])
                    if retry_path and run["run_attempt"] == attempt == 1 and not existing:
                        print(f"::warning::{link} — {reason}. Повторяем один раз.", flush=True)
                        api(retry_path, {})
                        attempt = 2
                        time.sleep(20)
                        continue
                raise CandidateRunError(link, reason)
            tag = package_tag(run)
            try:
                return verify_candidate(platform, tag, sha, keys)
            except (KeyError, ValueError, subprocess.SubprocessError) as error:
                if existing:
                    raise IncompleteCandidateError(tag) from error
                raise
        time.sleep(20)
    raise TimeoutError(f"{link}: ожидание не завершилось")


def main():
    sha = os.environ["GITHUB_SHA"]
    if (os.environ["GITHUB_REPOSITORY"] != REPO or os.environ["GITHUB_REF"] != "refs/heads/main"
            or not re.fullmatch("[0-9a-f]{40}", sha) or command("git", "rev-parse", "HEAD") != sha):
        raise ValueError("Требуется исходный main и точный SHA запуска")
    event = os.environ.get("GITHUB_EVENT_NAME")
    mode = os.environ.get("SONAR_CANDIDATE_PUSH_MODE", "")
    if not ((event == "workflow_dispatch" and not mode) or
            (event == "push" and mode in ("automatic", "request"))):
        raise ValueError("Требуется ручной запрос владельца или подтвержденный push")
    require_build_access = mode == "automatic"
    keys = update_keys.artifact_keys()
    if not keys:
        raise ValueError("Не настроена SONAR_UPDATE_CI_PUBLIC_KEYS на уровне репозитория или организации (не окружения); запросы сборок не отправлены")
    tags = command("git", "tag", "--points-at", sha).splitlines()
    build = int(command("git", "rev-list", "--count", sha))
    version = json.loads((ROOT / "windows/src-tauri/tauri.conf.json").read_text())["version"]
    success = True
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary, ThreadPoolExecutor(max_workers=3) as pool:
        print(f"## Кандидаты Sonar · `{sha}`", file=summary)
        jobs = {pool.submit(prepare, p, sha, tags, keys, build, version, require_build_access): p for p in PLATFORMS}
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
            except CandidateRunError as error:
                success = False
                message = error.report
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
