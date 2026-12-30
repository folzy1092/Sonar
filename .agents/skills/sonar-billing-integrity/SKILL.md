---
name: sonar-billing-integrity
description: Inspect or change Sonar Platega payments, subscriptions, trials, promotions, refunds and entitlement reconciliation without touching real funds or production accounts. Use when correctness of a financial or access-state transition is at stake.
---

# Sonar billing integrity

Read `AGENTS.md`. Determine the actual user request (audit, fix, test, or owner-authorized live operation). Stay on synthetic fixtures and isolated data unless a live check was independently authorized; never infer authority to charge, grant, refund or deploy from a code task.

## Trace the current transaction

- Read the applicable portions of `docs/TEST_TOPUP.md`, `docs/DEEP.md`, `docs/SONAR_PROMOTIONS.md`, `docs/SONAR_NEW_YEAR_2027.md` and the current trial/access policy. Older price/limit examples are not current production contracts.
- Follow actual checkout/API → `server/sonar/payments.py`, `platega.py`, `platega_live.py`, `platega_observation.py` → `premium.py`, `promotions.py` / `promo_settlement.py` and the account ledger/schema as relevant. Check bot/admin routes and user-facing state, not only provider status.
- Treat immutable server-side invoice attributes, expected amount/currency/merchant binding, order ID, independent provider verification and the durable grant/ledger as separate fields. Missing or contradictory legacy data means manual reconciliation, not automatic success. Never repair records by guessing or reissue a POST on ambiguous outcome.

## Regression matrix

Use existing `server/tests/test_payments.py`, `test_platega_live.py`, `test_admin_payments.py`, `test_promo_checkout.py`, `test_promotions_domain.py` and discover current trial/gift tests when applicable. Run targeted case(s), then impacted regression tests.

Include duplicate/concurrent delivery, callback before local state or polling, late confirmation, status mismatch, cancellation/chargeback/refund, timeout, restart, entitlement extension/idempotency and cross-account isolation as appropriate. Confirm no trial/promo change weakens payments or creates duplicate grants, and that new entitlement limits use current owner policy with no automatic activation.

Report exact reproduced scenario, fix, test/CI evidence, and any owner-facing manual reconciliation required. Keep test credentials/offline data private; never disclose account identifiers or secrets in public logs.
