#!/bin/sh
# Rewrites tools/gpu_driver/vk_entry_points.txt from the tree: every Vulkan entry point
# that is called directly (not through a PFN_ pointer, which needs no shim). Run this
# after adding a direct Vulkan call, then rebuild.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
out="$root/tools/gpu_driver/vk_entry_points.txt"
{
  echo "# Vulkan entry points this tree calls directly. gen_vk_shim.py writes one forwarding"
  echo "# definition per name so the calls reach the player's selected driver."
  echo "# Regenerate with: tools/gpu_driver/collect_entry_points.sh"
  grep -rhoE '(PFN_)?\bvk[A-Z][A-Za-z0-9]*[[:space:]]*\(' \
      --include=*.cpp --include=*.h --include=*.inc \
      "$root/android" "$root/runtime" 2>/dev/null \
    | grep -v '^PFN_' \
    | sed -E 's/[[:space:]]*\($//' \
    | sort -u
} > "$out.new"
# Keep only real Vulkan commands: names that the headers declare.
python3 - "$out.new" "$out" "${1:-}" <<'PY'
import re, sys, pathlib
new, out, include = sys.argv[1], sys.argv[2], sys.argv[3]
if not include:
    sys.exit("usage: collect_entry_points.sh <vulkan include dir>")
text = ""
for name in ("vulkan_core.h", "vulkan_android.h"):
    path = pathlib.Path(include) / name
    if path.is_file():
        text += path.read_text(errors="replace")
declared = set(re.findall(r"VKAPI_CALL\s+(vk\w+)\s*\(", text))
lines = pathlib.Path(new).read_text().splitlines()
kept = [l for l in lines if l.startswith("#") or l in declared]
pathlib.Path(out).write_text("\n".join(kept) + "\n")
pathlib.Path(new).unlink()
print(f"collect_entry_points: {len([l for l in kept if not l.startswith('#')])} entry points")
PY
