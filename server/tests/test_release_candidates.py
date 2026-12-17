from dataclasses import replace
from unittest import TestCase

from sonar.release_candidates import FileFingerprint, MainRunProof, StagedCandidate, select_for_owner


MAIN = "a" * 40
OTHER = "b" * 40
FILES = (FileFingerprint("Sonar.ipa", 1024, "1" * 64), FileFingerprint("sonar-artifact.jws", 512, "2" * 64))
CANDIDATE = StagedCandidate("opaque-object-123", "ios", "ios-build-1476", MAIN, 200, 1, 300, FILES,
                            "1.0.1", 1_800_000_000_000)
RUN = MainRunProof("folzy1092/Sonar", "folzy1092/Sonar", ".github/workflows/ios.yml", "push", "main",
                   MAIN, "completed", "success", 200, 300, 1, "ios-build-1476", FILES, "1.0.1", 1_800_000_000_000)


def select(candidates=(CANDIDATE,), proofs=(RUN,), **options):
    return select_for_owner(candidates, proofs, **{"enabled": True, "approved_main_sha": MAIN, **options})


class CandidateSelectionTest(TestCase):
    def test_opt_in_and_verified_main(self):
        self.assertIsNone(select(enabled=False))
        self.assertEqual(select(), (CANDIDATE,))
        for head in (None, "main", MAIN[:7], OTHER):
            with self.subTest(head=head):
                self.assertEqual(select(approved_main_sha=head), ())
        self.assertEqual(select(proofs=()), ())

    def test_untrusted_or_unfinished_workflows(self):
        for changes in ({"branch": "dev"}, {"head_sha": OTHER}, {"head_repository": "someone/Sonar"},
                        {"repository": "someone/Sonar"}, {"workflow": ".github/workflows/site.yml"},
                        {"event": "pull_request"}, {"event": "workflow_dispatch"}, {"status": "in_progress"},
                        {"conclusion": "cancelled"}, {"conclusion": "failure"}, {"run_attempt": 2}):
            with self.subTest(changes=changes):
                self.assertEqual(select(proofs=(replace(RUN, **changes),)), ())

    def test_names_or_drafts_do_not_establish_provenance(self):
        for changes in ({"tag": "ios-build-9999"}, {"platform": "android"}, {"head_sha": OTHER},
                        {"storage_id": "https://example.test/private"}, {"run_id": 201},
                        {"fingerprints": (replace(FILES[0], sha256="3" * 64), FILES[1])},
                        {"fingerprints": (replace(FILES[0], size=123), FILES[1])},
                        {"fingerprints": (FILES[0], FILES[0])}, {"fingerprints": FILES[:1]}):
            with self.subTest(changes=changes):
                self.assertEqual(select(candidates=(replace(CANDIDATE, **changes),)), ())
        self.assertEqual(select(proofs=(RUN, replace(RUN, conclusion="failure"))), ())

    def test_latest_valid_run_not_tag_text_and_no_backfill(self):
        new = replace(CANDIDATE, tag="ios-build-1400", run_id=201, run_number=301, storage_id="new")
        run = replace(RUN, tag=new.tag, run_id=201, run_number=301)
        self.assertEqual(select(candidates=(CANDIDATE, new), proofs=(RUN, run)), (new,))
        self.assertEqual(select(candidates=(CANDIDATE, new), proofs=(RUN, run),
                                published_tags=frozenset({new.tag})), ())
        self.assertEqual(select(candidates=(CANDIDATE,), proofs=(RUN, run)), ())
        broken = replace(new, fingerprints=FILES[:1])
        self.assertEqual(select(candidates=(CANDIDATE, broken), proofs=(RUN, run)), ())
        clone = replace(new, storage_id="other-object")
        self.assertEqual(select(candidates=(CANDIDATE, new, clone), proofs=(RUN, run)), ())

    def test_windows_needs_tauri_signature_and_platform_workflow(self):
        files = (replace(FILES[0], name="Sonar-setup.exe"), FILES[1],
                 FileFingerprint("Sonar-setup.exe.sig", 512, "3" * 64))
        windows = replace(CANDIDATE, platform="windows", tag="windows-v1.0.1+123", fingerprints=files, run_id=201,
                          run_number=301, version="1.0.1+123")
        run = replace(RUN, workflow=".github/workflows/windows.yml", tag=windows.tag, fingerprints=files,
                      run_id=201, run_number=301, version=windows.version)
        self.assertEqual(select(candidates=(CANDIDATE, windows), proofs=(RUN, run)), (windows, CANDIDATE))
        self.assertEqual(select(candidates=(windows,), proofs=(run, replace(run, fingerprints=files[:-1]))), ())
        self.assertEqual(select(candidates=(replace(windows, fingerprints=files[:-1]),),
                                proofs=(replace(run, fingerprints=files[:-1]),)), ())

    def test_android_can_join_same_main_batch_without_mixing_branch(self):
        files = (replace(FILES[0], name="Sonar.apk"), FILES[1])
        apk = replace(CANDIDATE, platform="android", tag="android-build-1476", run_id=202, fingerprints=files)
        run = replace(RUN, workflow=".github/workflows/android.yml", run_id=202, tag=apk.tag, fingerprints=files)
        self.assertEqual(select(candidates=(apk, CANDIDATE), proofs=(RUN, run)), (CANDIDATE, apk))
        self.assertEqual(select(candidates=(apk, CANDIDATE), proofs=(RUN, replace(run, branch="dev"))),
                         (CANDIDATE,))

    def test_latest_attempt_of_same_run_blocks_older_success(self):
        for status, conclusion in (("completed", "failure"), ("queued", ""), ("in_progress", ""), ("completed", "success")):
            with self.subTest(status=status, conclusion=conclusion):
                retry = replace(RUN, run_attempt=2, status=status, conclusion=conclusion, fingerprints=())
                self.assertEqual(select(proofs=(RUN, retry)), ())
