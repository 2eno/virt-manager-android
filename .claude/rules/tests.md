---
paths:
  - "app/src/test/**/*.kt"
---
# Tests
- Unit tests run offline. Tests against real services use `assumeTrue` on `VMA_IT_*` variables and must skip otherwise.
- Parser and XML tests use fixed sample data (round-trip through the parser).
- `AppScreenshotTest` writes `docs/screenshots`; do not edit screenshots by hand.
