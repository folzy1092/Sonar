"""Contract for a future owner-only staged release source. Not connected to the running bot.

The staging adapter must verify the protected main ref, workflow run and artifact provenance
through trusted APIs before producing MainRunProof. Draft fields are never that proof.
"""
from __future__ import annotations

import re
from dataclasses import dataclass

_REPO = "folzy1092/Sonar"
_SHA = re.compile(r"[0-9a-f]{40}")
_DIGEST = re.compile(r"[0-9a-f]{64}")
_VERSION = re.compile(r"[0-9A-Za-z][0-9A-Za-z.+-]{0,31}")
_STORAGE_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
_WORKFLOWS = {"windows": ".github/workflows/windows.yml", "ios": ".github/workflows/ios.yml",
              "android": ".github/workflows/android.yml"}
_EXECUTABLES = {"windows": "Sonar-setup.exe", "ios": "Sonar.ipa", "android": "Sonar.apk"}
_TAGS = {
    "windows": re.compile(r"windows-v[0-9]+\.[0-9]+\.[0-9]+[0-9A-Za-z.+-]{0,32}"),
    "ios": re.compile(r"ios-build-[1-9][0-9]{0,8}"),
    "android": re.compile(r"android-build-[1-9][0-9]{0,8}"),
}
_ARTIFACT_PROOF = "sonar-artifact.jws"
_WINDOWS_SIGNATURE = "Sonar-setup.exe.sig"


@dataclass(frozen=True)
class FileFingerprint:
    name: str
    size: int
    sha256: str


@dataclass(frozen=True)
class MainRunProof:
    """Trusted adapter output, never deserialize it from producer or draft metadata as-is."""

    repository: str
    head_repository: str
    workflow: str
    event: str
    branch: str
    head_sha: str
    status: str
    conclusion: str
    run_id: int
    run_number: int
    run_attempt: int
    tag: str
    fingerprints: tuple[FileFingerprint, ...]
    version: str
    published_at: int  # миллисекунды из проверенного контракта артефакта


@dataclass(frozen=True)
class StagedCandidate:
    storage_id: str  # opaque handle; the verified adapter must not treat it as a URL or filesystem path
    platform: str
    tag: str
    head_sha: str
    run_id: int
    run_attempt: int
    run_number: int
    fingerprints: tuple[FileFingerprint, ...]
    version: str
    published_at: int  # миллисекунды из проверенного контракта артефакта


def _files_match(candidate: StagedCandidate, proof: MainRunProof) -> bool:
    exe = _EXECUTABLES[candidate.platform]
    expected = {exe: 200 << 20, _ARTIFACT_PROOF: 64 << 10}
    if candidate.platform == "windows":
        expected[_WINDOWS_SIGNATURE] = 64 << 10
    files, verified = candidate.fingerprints, proof.fingerprints
    if len(files) != len(expected) or len(verified) != len(expected):
        return False
    if {item.name for item in files} != expected.keys():
        return False
    if not all(type(item.size) is int and 0 < item.size <= expected[item.name] and _DIGEST.fullmatch(item.sha256)
               for item in files):
        return False
    return set(files) == set(verified)


def _main_run(proof: MainRunProof, approved_main_sha: str, workflow: str) -> bool:
    return (
        proof.head_sha == approved_main_sha and proof.repository == proof.head_repository == _REPO
        and proof.branch == "main" and proof.event == "push" and proof.workflow == workflow
        and all(type(value) is int and value > 0 for value in (proof.run_id, proof.run_number, proof.run_attempt))
    )


def _matches(candidate: StagedCandidate, proof: MainRunProof, platform: str) -> bool:
    return bool(
        candidate.platform == platform and _TAGS[platform].fullmatch(candidate.tag)
        and _STORAGE_ID.fullmatch(candidate.storage_id)
        and candidate.tag == proof.tag and candidate.head_sha == proof.head_sha
        and candidate.version == proof.version and _VERSION.fullmatch(candidate.version)
        and type(candidate.published_at) is int and 0 < candidate.published_at <= 253402300799999
        and candidate.published_at == proof.published_at and candidate.run_number == proof.run_number
        and (platform != "windows" or candidate.tag == f"windows-v{candidate.version}")
        and candidate.run_id == proof.run_id and candidate.run_attempt == proof.run_attempt
        and _files_match(candidate, proof)
    )


def select_for_owner(
    candidates: tuple[StagedCandidate, ...],
    proofs: tuple[MainRunProof, ...],
    *,
    approved_main_sha: str | None,
    published_tags: frozenset[str] = frozenset(),
    enabled: bool = False,
) -> tuple[StagedCandidate, ...] | None:
    """None means opt-in is off; empty means no candidate. Never substitutes the legacy source.

    approved_main_sha must be an exact SHA already verified as the current protected main ref.
    Selection is a frozen set of handles. Before publishing, the future adapter must recheck the
    selected run and hash the bytes it actually reads, not resolve a new latest/tag.
    """
    if not enabled:
        return None
    if approved_main_sha is None or not _SHA.fullmatch(approved_main_sha):
        return ()

    by_run: dict[tuple[int, int], MainRunProof] = {}
    disputed_runs: set[tuple[int, int]] = set()
    for proof in proofs:
        key = (proof.run_id, proof.run_attempt)
        if key in by_run and by_run[key] != proof:
            disputed_runs.add(key)
        by_run[key] = proof

    result = []
    for platform, workflow in _WORKFLOWS.items():
        runs = [proof for proof in proofs if _main_run(proof, approved_main_sha, workflow)]
        if not runs:
            continue
        latest = max((proof.run_number, proof.run_attempt) for proof in runs)
        top = {proof for proof in runs if (proof.run_number, proof.run_attempt) == latest}
        if len(top) != 1:
            continue
        proof = top.pop()
        if ((proof.run_id, proof.run_attempt) in disputed_runs or proof.tag in published_tags
                or proof.status != "completed" or proof.conclusion != "success"):
            continue
        matches = {candidate for candidate in candidates if _matches(candidate, proof, platform)}
        if len(matches) == 1:
            result.append(matches.pop())
        # Missing or ambiguous staging for the newest successful run must not release an older run.
    return tuple(result)
