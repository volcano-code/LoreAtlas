# LoreAtlas development rules

- Build the approved Warhammer catalogue and reading navigation application.
- Keep catalogue facts, translation verification, and full-text access separate.
- Never fabricate a source, title, edition, licence, metric, or model execution.
- Do not include copyrighted novel text or copied marketing descriptions.
- Seed content is factual bibliographic metadata; AI/context/embedding/full-text permissions default false.
- PostgreSQL is the deployment database. H2 is an explicit local/test profile only.
- Java owns catalogue writes. Python consumes bounded catalogue APIs. Next.js renders real APIs.
- Every implementation must honour docs/contract.md; coordinate changes before editing another owner's files.
- Meaningful checks cover filtering, source validity, idempotence, access control, and failure states.
- Keep credentials out of code, logs, archives, and browser persistent storage.
- Do not claim later stages or external deployment are completed.
