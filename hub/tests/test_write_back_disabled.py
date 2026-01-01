# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Write-back to Apple Photos ships DISABLED in this release (it has not been validated against an isolated test
library). There is no setting, environment variable or route that turns it on: the module registry refuses
any write action, no registered module declares one, the task queue cannot carry one, and api_features never
advertises one. Synthetic data only."""

from __future__ import annotations

import pytest

from cloudbridge_hub import modules as modmod
from cloudbridge_hub.config import Settings
from cloudbridge_hub.features import api_features
from cloudbridge_hub.modules import REGISTRY, HubModule, ModuleRegistry, is_write_action
from conftest import Hub


def test_write_back_is_a_constant_not_a_setting(monkeypatch):
    assert modmod.WRITE_BACK_AVAILABLE is False
    for name in ("CB_WRITE_BACK_ENABLED", "CB_WRITEBACK_ENABLED"):
        monkeypatch.setenv(name, "true")
    s = Settings()
    assert not any("write" in f for f in vars(s)), "no Settings field may control write-back"
    assert not any("write" in f for f in api_features(s))


@pytest.mark.parametrize("module_id,action", [
    ("library", "set_favorite"), ("library", "add_to_album"), ("library", "create_album"),
    ("library", "remove_from_album"), ("edits", "apply"), ("edits", "revert"), ("edits", "save_copy"),
    ("library", "delete"), ("library", "hide"), ("library", "unhide"), ("library", "set_hidden"),
    ("writeback", "anything"), ("library", "write_metadata"), ("edits", "apply_recipe"),
])
def test_registry_refuses_every_write_action(module_id, action):
    assert is_write_action(module_id, action)
    with pytest.raises(ValueError, match="write-back is disabled"):
        ModuleRegistry().register(HubModule(id=module_id, task_actions=frozenset({action})))


def test_read_actions_still_register():
    reg = ModuleRegistry()
    reg.register(HubModule(id="library", task_actions=frozenset({"fetch_live", "fetch_variant"})))
    reg.register(HubModule(id="calendar", task_actions=frozenset({"refresh"})))
    assert reg.ids() == ["calendar", "library"]


def test_no_registered_module_declares_a_write_action(tmp_path):
    hub = Hub(tmp_path)  # create_app adds the library module to the registry it runs with
    try:
        for mid in REGISTRY.ids():
            mod = REGISTRY.get(mid)
            assert not [a for a in mod.task_actions if is_write_action(mid, a)], mid
    finally:
        hub.client.close()
        hub.db.close()


def test_task_queue_cannot_carry_a_write_action(tmp_path, monkeypatch):
    monkeypatch.setenv("CB_WRITE_BACK_ENABLED", "true")
    hub = Hub(tmp_path)
    try:
        assert REGISTRY.split_task_kind("library.fetch_live") == ("library", "fetch_live")   # reads are routed
        for kind in ("library.set_favorite", "library.add_to_album", "edits.apply", "edits.revert"):
            assert REGISTRY.split_task_kind(kind) is None
        st = hub.client.get("/api/v1/status", headers=hub.pair("device")[1]).json()
        assert not any("write" in f for f in st["api_features"])
    finally:
        hub.client.close()
        hub.db.close()
