---
paths:
  - "app/src/main/java/dev/virtmanager/android/ui/**/*.kt"
---
# Compose-UI
- Material 3 with dynamic color (Android 12+) and the fallback palette from `ui/theme`; no hard-coded colors.
- Light/dark/system theme and edge-to-edge must keep working.
- Reusable pieces live in `ui/components`; check there before adding new composables.
- Destructive actions (delete, force off, reset) need a confirmation.
- Navigation uses Navigation Compose with type-safe routes.
