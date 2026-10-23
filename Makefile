.PHONY: help android android-test ios ios-project ios-test ios-check ios-smoke core-test test
IOS_DESTINATION ?= platform=iOS Simulator,name=iPhone 16

help:
	@echo 'make android       Build Android debug APK'
	@echo 'make android-test  Run Android JVM tests and shared contracts'
	@echo 'make ios           Build iOS Simulator app (no signing)'
	@echo 'make ios-project   Regenerate the checked-in Xcode project (XcodeGen)'
	@echo 'make ios-test      Run iOS unit/UI tests; override IOS_DESTINATION as needed'
	@echo 'make ios-check     Compile-check Swift against iOS SDKs without a simulator'
	@echo 'make ios-smoke     Run offline AVPlayer integration checks in an isolated simulator app'
	@echo 'make core-test     Run Swift package tests on macOS'
	@echo 'make test          Run Android and Swift core tests on macOS'

android:
	./scripts/android.sh assembleDebug

android-test:
	./scripts/android.sh testDebugUnitTest

ios-project:
	xcodegen generate --spec apps/ios/project.yml

ios:
	xcodebuild -project apps/ios/TwoCentsPlayer.xcodeproj -scheme TwoCentsPlayer -sdk iphonesimulator -configuration Debug -derivedDataPath build/ios CODE_SIGNING_ALLOWED=NO build

ios-test:
	xcodebuild -project apps/ios/TwoCentsPlayer.xcodeproj -scheme TwoCentsPlayer -destination '$(IOS_DESTINATION)' -derivedDataPath build/ios CODE_SIGNING_ALLOWED=NO test

ios-check:
	./scripts/check-ios-swift.sh

ios-smoke:
	./scripts/ios-smoke.sh

core-test:
	swift test --package-path packages/PlayerCore

test: core-test android-test
