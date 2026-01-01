# CloudBridge contributor targets. The dev stack needs only Docker (no Mac, no Apple device): deploy/dev/README.md.
#
#   make dev-up            build and start the dev hub + mock connector (synthetic library)
#   make dev-pair-android  print a device pairing QR/URI for the Android app (use with adb reverse)
#   make dev-logs          follow the mock connector
#   make dev-down          stop the stack (volumes kept: same CA, data and pairings)
#   make dev-reset         stop the stack and delete its volumes (fresh CA, data and pairings)
#   make test-hub          hub test suite in a container built from hub/Dockerfile
#   make test-connector    only the dev-environment tests (dataset generator + mock connector)
#   make test-android      Android unit tests (needs JDK 17 and the Android SDK)

DEV_PROJECT   ?= cloudbridge-dev
CB_DEV_PORT   ?= 18650
HUB_TEST_TAG  ?= cloudbridge-hub-test:local
COMPOSE       := CB_DEV_PORT=$(CB_DEV_PORT) docker compose -f deploy/dev/compose.yaml -p $(DEV_PROJECT)
PYTEST_ARGS   ?= -q

# pytest inside the hub image: dev requirements (hash-pinned) go to /tmp, the repository is mounted read-only.
HUB_PYTEST = docker run --rm -v "$(CURDIR)":/src:ro -w /src/hub --entrypoint sh $(HUB_TEST_TAG) -c \
	'pip install -q --require-hashes --no-deps --target /tmp/dev -r requirements-dev.txt && \
	 env -u CB_IN_CONTAINER -u CB_BIND_HOST -u CB_DATA_DIR PYTHONPATH=/tmp/dev:/src/hub:/src/hub/tests \
	 python -m pytest -p no:cacheprovider $(PYTEST_ARGS) $(1)'

.PHONY: dev-up dev-down dev-reset dev-logs dev-status dev-pair-android test-hub test-connector test-android \
	hub-test-image

dev-up:
	$(COMPOSE) up -d --build
	@echo "Hub: https://127.0.0.1:$(CB_DEV_PORT) (loopback only). Mock connector log: make dev-logs"

dev-down:
	$(COMPOSE) down

dev-reset:
	$(COMPOSE) down -v --remove-orphans

dev-logs:
	$(COMPOSE) logs -f mock-connector

dev-status:
	$(COMPOSE) ps
	$(COMPOSE) exec hub cloudbridge-hub status

dev-pair-android:
	$(COMPOSE) exec hub cloudbridge-hub pair --role device --name android-dev
	@echo "Phone or emulator: adb reverse tcp:$(CB_DEV_PORT) tcp:$(CB_DEV_PORT), then scan the QR (or paste the URI)."

hub-test-image:
	docker build -t $(HUB_TEST_TAG) hub

test-hub: hub-test-image
	$(call HUB_PYTEST,)

test-connector: hub-test-image
	$(call HUB_PYTEST,tests/test_devenv_mock_connector.py)

test-android:
	cd android && ./gradlew testDebugUnitTest
