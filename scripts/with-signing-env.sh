#!/usr/bin/env bash
# Runs a command with the Marketplace signing secrets in its environment, read from
# ~/.jetbrains-signing (or $SIGNING_DIR), so they never live in this repository or your shell:
#
#   scripts/with-signing-env.sh ./gradlew signPlugin verifyPluginSignature
#   scripts/with-signing-env.sh ./gradlew publishPlugin
#
# Sets CERTIFICATE_CHAIN and PRIVATE_KEY from chain.crt and private_encrypted.pem.
# PRIVATE_KEY_PASSWORD comes from the login keychain (service "jetbrains-plugin-signing") or is
# asked for. PUBLISH_TOKEN comes from the keychain (service "jetbrains-marketplace-token") if it is
# stored there; it is only needed for publishPlugin. Values already in the environment win.
set -euo pipefail

dir="${SIGNING_DIR:-$HOME/.jetbrains-signing}"
for f in chain.crt private_encrypted.pem; do
    [[ -r "$dir/$f" ]] || { echo "error: $dir/$f not found; run scripts/generate-signing-key.sh" >&2; exit 1; }
done

keychain() { security find-generic-password -a "$USER" -s "$1" -w 2>/dev/null || true; }

export CERTIFICATE_CHAIN="${CERTIFICATE_CHAIN:-$(cat "$dir/chain.crt")}"
export PRIVATE_KEY="${PRIVATE_KEY:-$(cat "$dir/private_encrypted.pem")}"

if [[ -z "${PRIVATE_KEY_PASSWORD:-}" ]]; then
    PRIVATE_KEY_PASSWORD="$(keychain jetbrains-plugin-signing)"
    if [[ -z "$PRIVATE_KEY_PASSWORD" ]]; then
        read -r -s -p "Signing key passphrase: " PRIVATE_KEY_PASSWORD
        echo
    fi
    export PRIVATE_KEY_PASSWORD
fi
if [[ -z "${PUBLISH_TOKEN:-}" ]]; then
    token="$(keychain jetbrains-marketplace-token)"
    [[ -n "$token" ]] && export PUBLISH_TOKEN="$token"
fi

exec "$@"
