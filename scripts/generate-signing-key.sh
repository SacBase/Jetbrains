#!/usr/bin/env bash
# Creates the Marketplace signing key and self-signed certificate, as JetBrains documents in
# https://plugins.jetbrains.com/docs/intellij/plugin-signing.html, outside this repository.
#
#   scripts/generate-signing-key.sh [dir]     (default dir: ~/.jetbrains-signing)
#
# openssl asks for the passphrase itself (twice to set it, once more to sign the certificate), so it
# never appears on a command line or in shell history. Only the encrypted key is kept: the Gradle
# signPlugin task decrypts it with PRIVATE_KEY_PASSWORD. CERT_DAYS (default 365, as in the docs)
# sets how long the certificate is valid; CERT_SUBJECT sets its subject.
set -euo pipefail

dir="${1:-$HOME/.jetbrains-signing}"
days="${CERT_DAYS:-365}"
subject="${CERT_SUBJECT:-/CN=SaC JetBrains plugin}"

if [[ -e "$dir/private_encrypted.pem" || -e "$dir/chain.crt" ]]; then
    echo "error: $dir already holds a key or certificate; move them away first" >&2
    exit 1
fi
mkdir -p "$dir"
chmod 700 "$dir"
umask 077

echo "Generating a 4096-bit RSA key, encrypted with AES-256-CBC. Choose its passphrase:"
openssl genpkey -aes-256-cbc -algorithm RSA -pkeyopt rsa_keygen_bits:4096 -out "$dir/private_encrypted.pem"

echo "Creating the self-signed certificate ($days days). Enter the passphrase again:"
openssl req -new -x509 -key "$dir/private_encrypted.pem" -days "$days" -subj "$subject" -out "$dir/chain.crt"

chmod 600 "$dir/private_encrypted.pem" "$dir/chain.crt"
echo
openssl x509 -in "$dir/chain.crt" -noout -subject -enddate
echo "Key and certificate are in $dir. Back up that folder (e.g. in your password manager)."
echo "Optional, so releases don't ask for the passphrase: store it in the login keychain with"
echo "  security add-generic-password -a \"\$USER\" -s jetbrains-plugin-signing -w"
