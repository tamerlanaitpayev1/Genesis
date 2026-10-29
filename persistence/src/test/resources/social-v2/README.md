# Genuine social schema 2 fixtures

Copied without conversion from the completed personhood experiment before schema 3 changes on 2026-10-21.

- `checkpoint.json`: `runs/social/personhood/seed-1-abundant-memory-on-checkpoint.json`, tick 500. SHA-256 `6391ad008bcd749033b510a94bb210ce5609fb3411eb7c577bcfa2e40248818b`.
- `final.json`: `runs/social/personhood/seed-1-abundant-memory-on-final.json`, tick 1000. SHA-256 `46b4b257f56458873625859a87b4f6951a5d623acb6c4e26189f00759e141153`.

The migration test resumes the real checkpoint for 500 ticks and compares every state field with the independently saved final snapshot. Lifecycle migration adds disabled state; it must not infer elapsed biological time, ancestry or family decisions.
