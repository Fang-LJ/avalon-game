#!/usr/bin/env bash
# Uses only the existing MinIO container; secrets never leave its environment.
set -euo pipefail
: "${SSH_HOST:?Set SSH_HOST to the verified production SSH target}"
: "${SSH_IDENTITY:?Set SSH_IDENTITY to the existing SSH key path}"
version=${1:?Usage: publish-card-assets.sh v2, v3, or v4}
case "$version" in v2|v3|v4) ;; *) exit 1 ;; esac
ROOT=$(cd "$(dirname "$0")/.." && pwd)
SSH=(ssh -i "$SSH_IDENTITY" -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=10 "$SSH_HOST")
remote_dir=$("${SSH[@]}" 'mktemp -d /tmp/avalon-assets.XXXXXXXX')
[[ "$remote_dir" == /tmp/avalon-assets.* ]] || exit 1
scp -q -i "$SSH_IDENTITY" -o BatchMode=yes -o StrictHostKeyChecking=yes -r \
  "$ROOT/static-assets/avalon/cards/$version" "$ROOT/scripts/publish-card-assets-container.sh" \
  "$ROOT/static-assets/avalon/public-policy.json" "$SSH_HOST:$remote_dir/"
"${SSH[@]}" "sudo -n docker cp '$remote_dir' playmate-minio:'$remote_dir'; sudo -n docker exec playmate-minio sh '$remote_dir/publish-card-assets-container.sh' '$remote_dir' '$version'"
# Save policy and audit hashes only. The prior card images remain in their original prefixes.
backup_dir=$("${SSH[@]}" "sudo -n mkdir -p /opt/avalon-game/static-assets-backups; sudo -n mktemp -d /opt/avalon-game/static-assets-backups/cards-$version.XXXXXXXX")
[[ "$backup_dir" == "/opt/avalon-game/static-assets-backups/cards-$version".* ]] || exit 1
"${SSH[@]}" "sudo -n docker cp playmate-minio:'$remote_dir/original-policy.json' '$backup_dir/original-policy.json'; sudo -n docker cp playmate-minio:'$remote_dir/prior-before.sha256' '$backup_dir/prior-before.sha256'; sudo -n docker cp playmate-minio:'$remote_dir/prior-after.sha256' '$backup_dir/prior-after.sha256'"
echo "Policy and previous versions' integrity records: $backup_dir"
# Retain staging on failure for diagnosis. Only these generated temporary paths are removed.
"${SSH[@]}" "sudo -n docker exec playmate-minio rm -rf '$remote_dir'; rm -rf '$remote_dir'"
