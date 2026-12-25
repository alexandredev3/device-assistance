SERVER_PACKAGES := apps/server/node_modules/.package-lock.json

.PHONY: start install-app setup check lint lint-server lint-android test test-server test-android format

start: setup
	@scripts/start.sh

install-app:
	@scripts/install-app.sh

setup: $(SERVER_PACKAGES)

$(SERVER_PACKAGES): apps/server/package-lock.json
	npm --prefix apps/server ci

check: lint test

lint: lint-server lint-android

lint-server: setup
	npm --prefix apps/server run typecheck
	npm --prefix apps/server run lint
	npm --prefix apps/server run format:check

lint-android:
	cd apps/android && ./gradlew -w ktlintCheck lintDebug

test: test-server test-android

test-server: setup
	npm --prefix apps/server test

test-android:
	cd apps/android && ./gradlew -w testDebugUnitTest

format: setup
	npm --prefix apps/server run format
	cd apps/android && ./gradlew ktlintFormat
