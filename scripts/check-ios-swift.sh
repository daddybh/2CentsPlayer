#!/usr/bin/env bash
# Compiler validation only. This does not replace Xcode packaging or device/UI tests.
set -euo pipefail
repo_root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$repo_root"
for sdk in iphonesimulator iphoneos; do
  sdk_path="$(xcrun --sdk "$sdk" --show-sdk-path)"
  target='arm64-apple-ios17.0'
  if [[ "$sdk" == iphonesimulator ]]; then target="$target-simulator"; fi
  module_dir="$repo_root/build/ios-sdk-check/$sdk"
  mkdir -p "$module_dir"
  xcrun --sdk "$sdk" swiftc -emit-module -module-name PlayerCore -enable-testing \
    -target "$target" -sdk "$sdk_path" \
    packages/PlayerCore/Sources/PlayerCore/*.swift packages/PlayerCore/Sources/PlayerCore/Radio/*.swift \
    -emit-module-path "$module_dir/PlayerCore.swiftmodule"
  xcrun --sdk "$sdk" swiftc -emit-module -module-name TwoCentsPlayer -enable-testing -D DEBUG \
    -target "$target" -sdk "$sdk_path" -I "$module_dir" \
    apps/ios/TwoCentsPlayer/{App,Playback,Storage,Views}/*.swift -emit-module-path "$module_dir/TwoCentsPlayer.swiftmodule"
  platform_path="$(xcrun --sdk "$sdk" --show-sdk-platform-path)"
  for test_module in TwoCentsPlayerTests TwoCentsPlayerUITests; do
    xcrun --sdk "$sdk" swiftc -typecheck -module-name "$test_module" \
      -target "$target" -sdk "$sdk_path" -I "$module_dir" \
      -F "$platform_path/Developer/Library/Frameworks" -I "$platform_path/Developer/usr/lib" \
      "apps/ios/$test_module/"*.swift
  done
  echo "$sdk: app and test sources passed compiler checks"
done
