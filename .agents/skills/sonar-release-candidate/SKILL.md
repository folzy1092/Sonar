---
name: sonar-release-candidate
description: Verify or prepare Sonar build candidates, inspect failed CI, check bot delivery, and distinguish candidates from public releases. Use for requests about assembling, release readiness, signing, pipeline or bot availability; not for unrelated feature work.
---

# Sonar release candidate

Read root `AGENTS.md`; resolve the actual Git root and fresh origin/main. Treat authorization to prepare a candidate separately from permission to publish, deploy, promote or send a notification.

## Establish the current contract

- Inspect `.github/workflows/release-candidates.yml` and the requested platform workflow (`windows.yml`, `ios.yml`, `android.yml`, `macos.yml`). Read `docs/RELEASE_CANDIDATES.md`, `docs/UPDATE_CHANNELS.md` and `docs/RELEASE_GATES.md` as applicable. If docs and workflows differ, report the discrepancy and follow the current verified contract.
- Confirm the exact SHA, requested platform(s), trigger, release request file format and owner-controlled authorization from the actual workflow. The normal three-platform coordinator and separate macOS request have different contracts; do not assume "all" includes Mac.
- Check candidate ingestion in `server/sonar/builds.py`, bot selection in `server/sonar/bot/s_builds.py` and publishing in `server/sonar/bot/publishing.py`. Do not open secrets.

## Diagnose and report

1. Query existing runs for that SHA before requesting another build. Read failed job/step logs, distinguish cancelled/runners/compile/tests/signing/artifact failures, correct only the verified problem within the user's task.
2. Report checks, signed GitHub Release package/assets/metadata and bot availability independently. A green check, preview package, debug APK or Actions archive is not the normal candidate. If the owner screen is unavailable, state that rather than guessing.
3. For each requested platform record SHA, version, build number, exact run link and package status; for Mac also verify universal installer and update package according to its workflow. Use actual PUBLIC release metadata, not internal beta numbering, for release announcements.
4. Escalate an incomplete set or contradictory release metadata before promotion. No overwrite of signed artifacts, bypass of workflow gates, ad hoc ZIP, auto-promotion, production update or external publication solely because candidate preparation succeeded.
