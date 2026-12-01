#!/usr/bin/env bash
# Generate a long-lived SilentPulse release signing key OUTSIDE every repository.
#
#   scripts/generate-release-keystore.sh [key-dir]
#
# [key-dir] defaults to /mnt/development/keys/silentpulse, the canonical key
# store (backed up as one encrypted archive of /mnt/development/keys).
# Creates in it (0700; files 0600):
#   silentpulse-release.p12        PKCS12 keystore, RSA 4096, ~30 year validity
#   silentpulse-release.password   random store/key password (never printed)
#   signing.properties             consumed via SILENTPULSE_SIGNING_PROPERTIES
#   cert-sha256.txt                signer certificate SHA-256 (public, for F-Droid)
# Never overwrites an existing keystore.
set -euo pipefail

KEY_DIR=${1:-/mnt/development/keys/silentpulse}
ALIAS=silentpulse
STORE="$KEY_DIR/silentpulse-release.p12"
PASSFILE="$KEY_DIR/silentpulse-release.password"
PROPS="$KEY_DIR/signing.properties"
CERT="$KEY_DIR/cert-sha256.txt"

case "$(realpath -m "$KEY_DIR")" in
  "$(git rev-parse --show-toplevel 2>/dev/null || echo /nonexistent)"*)
    echo "Refusing to create signing keys inside a git repository" >&2; exit 1 ;;
esac

umask 077
mkdir -p "$KEY_DIR"
chmod 700 "$KEY_DIR"

if [ -e "$STORE" ]; then
  echo "Keystore already exists, not regenerating: $STORE"
else
  head -c 48 /dev/urandom | base64 | tr -d '/+=\n' | head -c 48 > "$PASSFILE"
  chmod 600 "$PASSFILE"
  # PKCS12 uses one password for the store and the key.
  keytool -genkeypair -noprompt \
    -keystore "$STORE" -storetype PKCS12 \
    -alias "$ALIAS" -keyalg RSA -keysize 4096 -sigalg SHA256withRSA \
    -validity 10950 \
    -dname "CN=SilentPulse, O=KonTy" \
    -storepass:file "$PASSFILE"
  chmod 600 "$STORE"
fi

cat > "$PROPS" <<EOF
storeFile=$STORE
storePasswordFile=$PASSFILE
keyAlias=$ALIAS
keyPasswordFile=$PASSFILE
EOF
chmod 600 "$PROPS"

keytool -list -v -keystore "$STORE" -storetype PKCS12 -alias "$ALIAS" \
    -storepass:file "$PASSFILE" \
  | sed -n 's/^[[:space:]]*SHA256: //p' | tr -d ':' | tr 'A-F' 'a-f' > "$CERT"
chmod 600 "$CERT"
[ -s "$CERT" ] || { echo "Could not read certificate fingerprint" >&2; exit 1; }
echo "Certificate SHA-256: $(cat "$CERT")"
