SERVER_PACKAGES := apps/server/node_modules/.package-lock.json

.PHONY: start install-app setup check check-server check-android format

start: setup
	@scripts/start.sh

install-app:
	@scripts/install-app.sh

setup: $(SERVER_PACKAGES)

$(SERVER_PACKAGES): apps/server/package-lock.json
	npm --prefix apps/server ci

check: check-server check-android

check-server: setup
	npm --prefix apps/server run check

check-android:
	cd apps/android && ./gradlew -w ktlintCheck lintDebug testDebugUnitTest

format: setup
	npm --prefix apps/server run format
	cd apps/android && ./gradlew ktlintFormat
