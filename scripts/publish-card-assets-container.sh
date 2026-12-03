#!/bin/sh
set -eu
stage=$1
version=$2
case "$stage" in /tmp/avalon-assets.*) ;; *) exit 1 ;; esac
case "$version" in v2|v3|v4) ;; *) exit 1 ;; esac
[ -n "${MINIO_ROOT_USER:-}" ] && [ -n "${MINIO_ROOT_PASSWORD:-}" ]
lock=/tmp/avalon-card-upload.lock
mkdir "$lock" || { echo 'Another card publication is active' >&2; exit 1; }
MC_CONFIG_DIR=''
trap 'if [ -n "$MC_CONFIG_DIR" ]; then rm -rf "$MC_CONFIG_DIR"; fi; rmdir "$lock"' EXIT
MC_CONFIG_DIR=$(mktemp -d /tmp/avalon-mc.XXXXXXXX)
export MC_CONFIG_DIR
mc alias set cards http://127.0.0.1:9000 "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD" --api S3v4 --path on >/dev/null 2>&1 || {
  echo 'MinIO authentication failed' >&2; exit 1;
}
bucket=cards/avalon-assets
source="$stage/$version"
set -- "$source"/*/*.png
expected_count=19
if [ "$version" = v4 ]; then
  expected_count=21
  [ -f "$source/roles/loyal-servant-male.png" ] && [ -f "$source/roles/loyal-servant-female.png" ]
fi
[ "$#" -eq "$expected_count" ] || { echo "Expected exactly $expected_count cards" >&2; exit 1; }
mc stat "$bucket" >/dev/null

# Match the exact known read-only policies. Any outside policy remains untouched.
policy() {
  printf '%s%s%s\n' '{"Statement":[{"Action":["s3:GetObject"],"Effect":"Allow","Principal":{"AWS":["*"]},"Resource":[' "$1" ']}],"Version":"2012-10-17"}'
}
v1='"arn:aws:s3:::avalon-assets/cards/v1/*"'
v2="$v1,\"arn:aws:s3:::avalon-assets/cards/v2/*\""
v3="$v2,\"arn:aws:s3:::avalon-assets/cards/v3/*\""
v4="$v3,\"arn:aws:s3:::avalon-assets/cards/v4/*\""
original=$(mc anonymous get-json "$bucket")
case "$version" in
  v2)
    previous=$(policy "$v1")
    wanted=$(policy "$v2")
    prior_versions=v1
    ;;
  v3)
    previous=$(policy "$v2")
    wanted=$(policy "$v3")
    prior_versions='v1 v2'
    ;;
  v4)
    previous=$(policy "$v3")
    wanted=$(policy "$v4")
    prior_versions='v1 v2 v3'
    staged_policy=$(tr -d '[:space:]' < "$stage/public-policy.json")
    expected_policy="{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[\"*\"]},\"Action\":[\"s3:GetObject\"],\"Resource\":[$v4]}]}"
    [ "$staged_policy" = "$expected_policy" ] || { echo 'Unexpected V4 policy file' >&2; exit 1; }
    ;;
esac
[ "$original" = "$previous" ] || [ "$original" = "$wanted" ] || { echo 'Unexpected bucket policy; refusing to replace it' >&2; exit 1; }
printf '%s\n' "$original" > "$stage/original-policy.json"

snapshot_prior() {
  for prior in $prior_versions; do
    for file in "$source"/*/*.png; do
      relative=${file#"$source/"}
      case "$relative" in roles/loyal-servant-male.png|roles/loyal-servant-female.png) continue ;; esac
      if [ "$prior" = v1 ]; then relative="${relative%.png}.jpg"; fi
      mc cat "$bucket/cards/$prior/$relative" > "$stage/existing.bin"
      digest=$(sha256sum "$stage/existing.bin")
      printf '%s  %s/%s\n' "${digest%% *}" "$prior" "$relative"
    done
  done
}
check_remote_hash() {
  mc cat "$target" > "$stage/existing.bin"
  local_hash=$(sha256sum "$file")
  remote_hash=$(sha256sum "$stage/existing.bin")
  [ "${local_hash%% *}" = "${remote_hash%% *}" ]
}

snapshot_prior > "$stage/prior-before.sha256"
# Validate every existing target before writing any objects to this immutable prefix.
for file in "$@"; do
  relative=${file#"$source/"}
  target="$bucket/cards/$version/$relative"
  if mc stat "$target" >/dev/null 2>&1; then
    check_remote_hash || { echo "Immutable collision: $relative" >&2; exit 1; }
  fi
done
for file in "$@"; do
  relative=${file#"$source/"}
  target="$bucket/cards/$version/$relative"
  if ! mc stat "$target" >/dev/null 2>&1; then
    mc cp --attr 'Content-Type=image/png;Cache-Control=public,max-age=31536000,immutable' "$file" "$target" >/dev/null
  fi
  check_remote_hash || { echo "Upload mismatch: $relative" >&2; exit 1; }
  echo "Verified: cards/$version/$relative"
done
snapshot_prior > "$stage/prior-after.sha256"
before_hash=$(sha256sum "$stage/prior-before.sha256")
after_hash=$(sha256sum "$stage/prior-after.sha256")
[ "${before_hash%% *}" = "${after_hash%% *}" ] || {
  echo 'Previous card version integrity changed; refusing policy update' >&2; exit 1;
}
if [ "$original" != "$wanted" ]; then
  if [ "$version" = v4 ]; then
    mc anonymous set-json "$stage/public-policy.json" "$bucket" >/dev/null
  else
    printf '%s\n' "$wanted" > "$stage/requested-policy.json"
    mc anonymous set-json "$stage/requested-policy.json" "$bucket" >/dev/null
  fi
  if [ "$(mc anonymous get-json "$bucket")" != "$wanted" ]; then
    mc anonymous set-json "$stage/original-policy.json" "$bucket" >/dev/null
    echo 'Policy verification failed; restored the previous policy' >&2
    exit 1
  fi
fi
echo "$expected_count $version PNG cards verified; previous versions unchanged; anonymous GetObject only."
