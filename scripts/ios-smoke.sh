#!/usr/bin/env bash
# Run the real AVPlayer/store integration in an isolated, offline simulator app.
# This bypasses Xcode packaging, not code checks; it is not a replacement for UI tests.
set -euo pipefail
repo_root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$repo_root"
sdk_path="$(xcrun --sdk iphonesimulator --show-sdk-path)"
arch="$(uname -m)"
target="$arch-apple-ios17.0-simulator"
output="$repo_root/build/ios-functional-smoke"
app_path="$output/TwoCentsPlayerSmoke.app"
mkdir -p "$app_path"
python3 - "$output/Smoke.entitlements" <<'PYENT'
import plistlib,sys
from pathlib import Path
identifier='TWOCENTS99.com.twocents.player.smoke'
Path(sys.argv[1]).write_bytes(plistlib.dumps({'application-identifier':identifier,'keychain-access-groups':[identifier]}))
PYENT
xcrun --sdk iphonesimulator swiftc -emit-library -static -emit-module -module-name PlayerCore \
  -target "$target" -sdk "$sdk_path" \
  packages/PlayerCore/Sources/PlayerCore/*.swift packages/PlayerCore/Sources/PlayerCore/Radio/*.swift \
  -emit-module-path "$output/PlayerCore.swiftmodule" -o "$output/libPlayerCore.a"
app_sources=()
for source_file in apps/ios/TwoCentsPlayer/{App,Playback,Storage,Views}/*.swift; do
  if [[ "$source_file" != */TwoCentsPlayerApp.swift ]]; then app_sources+=("$source_file"); fi
done
xcrun --sdk iphonesimulator swiftc -emit-executable -module-name TwoCentsPlayer -D DEBUG \
  -target "$target" -sdk "$sdk_path" -I "$output" -L "$output" -lPlayerCore -lz \
  "${app_sources[@]}" apps/ios/SmokeTests/SmokeApp.swift \
  -Xlinker -sectcreate -Xlinker __TEXT -Xlinker __entitlements -Xlinker "$output/Smoke.entitlements" \
  -o "$app_path/TwoCentsPlayerSmoke"
python3 - "$app_path/Info.plist" <<'PY'
import plistlib,sys
from pathlib import Path
info=plistlib.loads(Path('apps/ios/TwoCentsPlayer/Resources/Info.plist').read_bytes())
info.update(CFBundleExecutable='TwoCentsPlayerSmoke',CFBundleIdentifier='com.twocents.player.smoke',
            CFBundleName='TwoCentsPlayerSmoke',CFBundleDisplayName='2Cents 功能测试',
            CFBundleShortVersionString='1.0',CFBundleVersion='1',MinimumOSVersion='17.0',
            CFBundleSupportedPlatforms=['iPhoneSimulator'],UIDeviceFamily=[1,2])
Path(sys.argv[1]).write_bytes(plistlib.dumps(info))
PY
codesign --force --sign - "$app_path"
simctl_bin='/Library/Developer/PrivateFrameworks/CoreSimulator.framework/Versions/A/Resources/bin/simctl'
if [[ ! -x "$simctl_bin" ]]; then simctl_bin="$(xcrun --find simctl)"; fi
device="${SIMULATOR_UDID:-}"
if [[ -z "$device" ]]; then
  device="$("$simctl_bin" list devices available -j | python3 -c 'import json,sys; d=json.load(sys.stdin); devices=[x for runtime,group in d["devices"].items() if "iOS" in runtime for x in group if x["name"].startswith("iPhone")]; devices.sort(key=lambda x:x["state"]!="Booted"); print(devices[0]["udid"] if devices else "")')"
fi
if [[ -z "$device" ]]; then echo 'No available iPhone simulator. Install an iOS runtime in Xcode.' >&2; exit 1; fi
"$simctl_bin" boot "$device" 2>/dev/null || true
"$simctl_bin" bootstatus "$device" -b
"$simctl_bin" install "$device" "$app_path"
run_token="$(uuidgen)"
SIMCTL_CHILD_TWOCENTS_SMOKE_RUN="$run_token" "$simctl_bin" launch --terminate-running-process "$device" com.twocents.player.smoke
data_dir="$("$simctl_bin" get_app_container "$device" com.twocents.player.smoke data)"
report="$data_dir/Documents/functional-smoke-$run_token.json"
for ((attempt=0; attempt<120; attempt++)); do
  if [[ -f "$report" ]]; then break; fi
  sleep 1
done
if [[ ! -f "$report" ]]; then echo "Smoke app did not produce a report; check the simulator crash log." >&2; exit 1; fi
cp "$report" "$output/results.json"
python3 - "$output/results.json" <<'PY'
import json,sys
results=json.load(open(sys.argv[1]))['results']
for result in results:
 print(('PASS' if result['passed'] else 'FAIL')+' '+result['name']+': '+result['detail'])
print(f"{sum(r['passed'] for r in results)}/{len(results)} simulator integration checks passed")
sys.exit(0 if results and all(r['passed'] for r in results) else 1)
PY
