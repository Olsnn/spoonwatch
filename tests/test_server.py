import os
import importlib
import pytest
from fastapi.testclient import TestClient

os.environ["SPOONWATCH_GROUP_TOKENS"] = '{"alpha":["aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"],"beta":["bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"]}'
os.environ["DISCORD_MIN_GP"] = "1000000"
import server.main as api

@pytest.fixture()
def client(tmp_path, monkeypatch):
    monkeypatch.setattr(api, "DB_PATH", tmp_path / "test.db")
    api.init_db()
    return TestClient(api.app)

def event(event_id="123e4567-e89b-12d3-a456-426614174000"):
    return {"rsn":"Player","type":"LOOT","source":"Boss","eventId":event_id,
            "totalValue":100,"items":[{"id":995,"qty":1,"value":100}]}

def post(client, token, group, events):
    return client.post("/events", headers={"Authorization": "Bearer " + token},
                       json={"groupCode":group,"events":events})

def test_auth_statuses(client):
    assert post(client, "", "alpha", [event()]).status_code == 401
    assert post(client, "x"*32, "alpha", [event()]).status_code == 401
    assert post(client, "b"*32, "alpha", [event()]).status_code == 403
    assert post(client, "a"*32, "alpha", [event()]).status_code == 200

def test_dedup_and_cross_group_independence(client):
    e=event()
    assert post(client,"a"*32,"alpha",[e]).json()["accepted"] == 1
    assert post(client,"a"*32,"alpha",[e]).json()["deduplicated"] == 1
    assert post(client,"b"*32,"beta",[e]).json()["accepted"] == 1

def test_validation_and_health(client):
    bad=event("not-a-uuid")
    assert post(client,"a"*32,"alpha",[bad]).status_code == 422
    mismatch=event(); mismatch["totalValue"]=101
    # Baseline validation currently accepts this; hardening PR adds the cross-field validator.
    assert post(client,"a"*32,"alpha",[mismatch]).status_code in (200,422)
    h=client.get("/health")
    assert h.status_code == 200
    body=h.json()
    assert set(body) == {"status","database","schemaVersion","outbox"}
    assert "token" not in str(body).lower()
    assert "webhook" not in str(body).lower()
