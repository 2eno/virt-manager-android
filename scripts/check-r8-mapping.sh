#!/usr/bin/env bash
# Verifies that the R8 keep rules still protect what is looked up reflectively at runtime:
#  - @Serializable models: the Companion class (identity-mapped) still has serializer(), and the
#    generated $$serializer still exposes INSTANCE under its original name.
#  - JSch and Bouncy Castle classes are neither renamed nor removed.
# Usage: scripts/check-r8-mapping.sh [path/to/mapping.txt]  (run after ./gradlew assembleRelease)
set -euo pipefail

MAPPING="${1:-app/build/outputs/mapping/release/mapping.txt}"
[ -f "$MAPPING" ] || { echo "mapping file not found: $MAPPING" >&2; exit 2; }

P=dev.virtmanager.android
# Classes with a generated Companion.serializer() (enums and classes; plain objects have none).
COMPANIONS=(
  "$P.data.AuthMethod" "$P.data.ConnectionProfile"
  "$P.ui.EditConnectionRoute" "$P.ui.HostRoute" "$P.ui.VmRoute" "$P.ui.XmlEditRoute"
  "$P.ui.HwRoute" "$P.ui.NewVmRoute" "$P.ui.VncRoute" "$P.ui.SerialRoute"
)
# Classes with a generated $$serializer (not enums).
SERIALIZERS=("${COMPANIONS[@]:1}")
# Classes that must keep their exact name.
IDENTITY=(
  "$P.ui.ConnectionsRoute"
  com.jcraft.jsch.JSch com.jcraft.jsch.Session com.jcraft.jsch.jce.SHA256
  org.bouncycastle.jce.provider.BouncyCastleProvider
)

fail=0
err() { echo "R8 check FAILED: $*" >&2; fail=1; }

# block <class-header> -> prints the member lines of that class entry in the mapping.
block() {
  awk -v h="$1" 'index($0, h) == 1 { on = 1; next } on && /^[^ #]/ { exit } on { print }' "$MAPPING"
}

for c in "${COMPANIONS[@]}"; do
  h="$c\$Companion -> $c\$Companion:"
  grep -qxF -- "$h" "$MAPPING" || { err "$c\$Companion removed or renamed"; continue; }
  block "$h" | grep -Eq 'KSerializer serializer\(.*-> serializer$' \
    || err "$c\$Companion lost serializer()"
done
for c in "${SERIALIZERS[@]}"; do
  h="$c\$\$serializer -> "
  grep -qF -- "$h" "$MAPPING" || { err "$c\$\$serializer removed"; continue; }
  block "$h" | grep -Eq ' INSTANCE -> INSTANCE$' || err "$c\$\$serializer.INSTANCE renamed or removed"
done
for c in "${IDENTITY[@]}"; do
  grep -qxF -- "$c -> $c:" "$MAPPING" || err "$c was removed or renamed"
done

[ "$fail" -eq 0 ] && echo "R8 mapping check passed."
exit "$fail"
