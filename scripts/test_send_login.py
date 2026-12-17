"""Tests for send-login.py. They use made-up databases only, never a real profile."""

import builtins
import hashlib
import importlib.util
import json
import os
import socket
import sqlite3
import subprocess
import threading
from pathlib import Path

import pytest
from cryptography.hazmat.primitives import padding
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

spec = importlib.util.spec_from_file_location("send_login", Path(__file__).with_name("send-login.py"))
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

VALUES = {"c_user": "100SECRET", "xs": "7%3ASECRETxs", "datr": "SECRETdatr"}
FUTURE = 20_000_000_000_000_000  # microseconds from 1601, about the year 2234


IG_VALUES = {"sessionid": "SECRETsession", "csrftoken": "SECRETcsrf", "ds_user_id": "42"}


def make_db(path, rows, *, expires_utc=FUTURE, version=24, prefix=b"v10", password=b"peanuts", host=".facebook.com"):
    """Write a cookie database laid out and encrypted as Chromium does it on Linux."""
    key = hashlib.pbkdf2_hmac("sha1", password, b"saltysalt", 1, 16)
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    db = sqlite3.connect(path)
    db.execute("CREATE TABLE meta (key TEXT, value TEXT)")
    db.execute("INSERT INTO meta VALUES ('version', ?)", (str(version),))
    db.execute(
        "CREATE TABLE cookies (host_key TEXT, name TEXT, value TEXT, encrypted_value BLOB, expires_utc INTEGER,"
        " top_frame_site_key TEXT NOT NULL DEFAULT '')"
    )
    for name, value in rows.items():
        plain = value.encode()
        if version >= 24:
            plain = hashlib.sha256(host.encode()).digest() + plain
        pad = padding.PKCS7(128).padder()
        enc = Cipher(algorithms.AES(key), modes.CBC(b" " * 16)).encryptor()
        blob = prefix + enc.update(pad.update(plain) + pad.finalize()) + enc.finalize()
        db.execute("INSERT INTO cookies VALUES (?, ?, '', ?, ?, '')", (host, name, blob, expires_utc))
    db.commit()
    db.close()


def test_reads_the_three_cookies(tmp_path):
    make_db(tmp_path / "c", {**VALUES, "sb": "other"})
    assert mod.read_cookies(tmp_path / "c", lambda: b"unused") == VALUES


def test_ignores_a_partitioned_cookie(tmp_path):
    """One a facebook.com frame on another site got. It is not the login's."""
    make_db(tmp_path / "c", VALUES)
    db = sqlite3.connect(tmp_path / "c")
    db.execute("INSERT INTO cookies SELECT host_key, 'datr', value, encrypted_value, expires_utc,"
               " 'https://other.example' FROM cookies WHERE name = 'xs'")
    db.commit()
    db.close()
    assert mod.read_cookies(tmp_path / "c", lambda: b"unused") == VALUES


def test_reads_a_keyring_encrypted_database(tmp_path):
    make_db(tmp_path / "c", VALUES, prefix=b"v11", password=b"from-keyring")
    assert mod.read_cookies(tmp_path / "c", lambda: b"from-keyring") == VALUES


@pytest.mark.parametrize("rows, kwargs, says", [
    ({"c_user": "1", "datr": "2"}, {}, "xs"),            # missing
    (VALUES, {"expires_utc": 1}, "expired"),
    (VALUES, {"password": b"wrong", "prefix": b"v11"}, "decrypt"),
])
def test_refuses_bad_cookies(tmp_path, rows, kwargs, says):
    make_db(tmp_path / "c", rows, **kwargs)
    with pytest.raises(mod.Refused, match=says) as e:
        mod.read_cookies(tmp_path / "c", lambda: b"peanuts")
    assert "SECRET" not in str(e.value)


def test_missing_database_is_refused(tmp_path):
    with pytest.raises(mod.Refused, match="cookie database"):
        mod.read_cookies(tmp_path / "c", lambda: b"unused")
    assert not (tmp_path / "c").exists()


def test_open_browser_is_refused(tmp_path):
    (tmp_path / "SingletonLock").symlink_to(f"host-{os.getpid()}")
    assert mod.chromium_running(tmp_path)


def test_a_lock_left_behind_is_not_a_running_browser(tmp_path):
    assert not mod.chromium_running(tmp_path)
    done = subprocess.Popen(["true"])
    done.wait()
    (tmp_path / "SingletonLock").symlink_to(f"my-host-{done.pid}")
    assert not mod.chromium_running(tmp_path)


def test_devices():
    listing = ("List of devices attached\n"
               "R58 device usb:1-2 model:A\n"
               "100.64.0.1:5555 device model:B\n"
               "192.168.1.20:5555 device model:C\n")
    route = lambda dev: lambda *a, **k: subprocess.CompletedProcess(a, 0, f"x dev {dev} src y", "")
    mod.check_device("R58", listing)
    mod.check_device("100.64.0.1:5555", listing, route("tailscale0"))
    for serial, dev in [("192.168.1.20:5555", "wlan0"), ("100.64.0.1:5555", "wlan0")]:
        with pytest.raises(mod.Refused, match="not encrypted"):
            mod.check_device(serial, listing, route(dev))
    with pytest.raises(mod.Refused, match="--serial"):
        mod.pick_device(None, listing)


def fake_adb(port=0, listing="List of devices attached\nemulator-5554 device\n"):
    """A stand-in for subprocess.run that records every command."""
    commands = []

    def run(command, *args, **kwargs):
        commands.append(command)
        if "devices" in command:
            out = listing
        elif "tcp:0" in command:
            out = f"{port}\n"
        else:
            out = ""
        return subprocess.CompletedProcess(command, 0, out, "")

    return run, commands


class Phone:
    """A local server in place of the app: records the lines, then replies once."""

    def __init__(self, reply):
        self.lines = []
        self.reply = reply
        self.server = socket.create_server(("127.0.0.1", 0))
        self.port = self.server.getsockname()[1]
        self.thread = threading.Thread(target=self.serve, daemon=True)
        self.thread.start()

    def serve(self):
        connection, _ = self.server.accept()
        with connection, connection.makefile("rb") as stream:
            self.lines.append(stream.readline())
            connection.sendall(self.reply)

    def close(self):
        self.thread.join(5)
        self.server.close()


def removed(commands, port):
    return ["adb", "-s", "emulator-5554", "forward", "--remove", f"tcp:{port}"] in commands


def test_send(capsys):
    phone = Phone(b"ok\n")
    run, commands = fake_adb(phone.port)
    mod.send("012345", VALUES, "emulator-5554", run)
    phone.close()
    assert [json.loads(line) for line in phone.lines] == [VALUES]
    assert phone.lines[0].endswith(b"\n")
    assert commands[0] == ["adb", "-s", "emulator-5554", "forward", "tcp:0", "localabstract:um-login-012345"]
    assert removed(commands, phone.port)
    assert "SECRET" not in str(commands)
    assert capsys.readouterr().out == "Sent. The phone shows the result.\n"


@pytest.mark.parametrize("reply, says", [
    (b"", "nothing is listening"),
    (b"error: missing\n", "error: missing"),
])
def test_send_failures_remove_the_forward(reply, says):
    phone = Phone(reply)
    run, commands = fake_adb(phone.port)
    with pytest.raises(mod.Refused, match=says) as e:
        mod.send("012345", VALUES, "emulator-5554", run)
    phone.close()
    assert removed(commands, phone.port)
    assert "SECRET" not in str(e.value)


@pytest.mark.parametrize("code", ["", "12345", "1234567", "12345a", "١٢٣٤٥٦"])
def test_a_wrong_shaped_code_runs_nothing(code):
    run, commands = fake_adb()
    with pytest.raises(mod.Refused, match="6 digits"):
        mod.send(code, VALUES, "emulator-5554", run)
    assert commands == []


def test_main_sends_and_prints_no_value(tmp_path, monkeypatch, capsys):
    make_db(tmp_path / "Default" / "Cookies", VALUES)
    phone = Phone(b"ok\n")
    run, commands = fake_adb(phone.port)
    monkeypatch.setattr(mod.subprocess, "run", run)
    monkeypatch.setattr(builtins, "input", lambda prompt: " 012345 ")
    assert mod.main(["--profile", str(tmp_path)]) == 0
    phone.close()
    assert [json.loads(line) for line in phone.lines] == [VALUES]
    output = capsys.readouterr()
    assert "SECRET" not in output.out + output.err


def test_main_prints_no_value(tmp_path, monkeypatch, capsys):
    make_db(tmp_path / "Default" / "Cookies", VALUES)
    run, _ = fake_adb(listing="List of devices attached\n192.168.1.20:5555 device\n")
    monkeypatch.setattr(mod.subprocess, "run", run)
    assert mod.main(["--profile", str(tmp_path)]) == 1
    output = capsys.readouterr()
    assert "not encrypted" in output.out + output.err
    assert "SECRET" not in output.out + output.err
    assert "Traceback" not in output.out + output.err


def test_main_refuses_an_open_browser_first(tmp_path, monkeypatch, capsys):
    (tmp_path / "SingletonLock").symlink_to(f"host-{os.getpid()}")
    run, commands = fake_adb()
    monkeypatch.setattr(mod.subprocess, "run", run)
    assert mod.main(["--profile", str(tmp_path)]) == 1
    assert commands == []
    assert "Close Chromium" in capsys.readouterr().err


def test_failed_forward_removal_does_not_hide_the_reply(capsys):
    phone = Phone(b"ok\n")
    run, commands = fake_adb(phone.port)

    def failing(command, *args, **kwargs):
        if "--remove" in command:
            commands.append(command)
            return subprocess.CompletedProcess(command, 1, "", "error: listener not found")
        return run(command, *args, **kwargs)

    mod.send("012345", VALUES, "emulator-5554", failing)
    phone.close()
    captured = capsys.readouterr()
    assert "Sent." in captured.out
    assert "error: listener not found" in captured.err


def test_failed_forward_setup_shows_adb_stderr():
    def failing(command, *args, **kwargs):
        raise subprocess.CalledProcessError(1, command, "", "error: device offline")

    with pytest.raises(mod.Refused, match="device offline"):
        mod.send("012345", VALUES, "emulator-5554", failing)


def test_keyring_password(monkeypatch):
    class Item:
        def __init__(self, locked, unlocks=True):
            self.locked, self.unlocks = locked, unlocks

        def is_locked(self):
            return self.locked

        def unlock(self):
            return self.unlocks

        def get_secret(self):
            return b"peanuts"

    class Fake:
        items = [Item(False)]

        class exceptions:
            class SecretStorageException(Exception):
                pass

        dbus_init = staticmethod(lambda: object())
        search_items = staticmethod(lambda connection, attrs: Fake.items)

    monkeypatch.setitem(__import__("sys").modules, "secretstorage", Fake)
    assert mod.keyring_password() == b"peanuts"
    Fake.items = []
    with pytest.raises(mod.Refused, match="keyring"):
        mod.keyring_password()


def test_keyring_password_unlocks_a_locked_item(monkeypatch):
    class Item:
        def __init__(self):
            self.locked = True

        def is_locked(self):
            return self.locked

        def unlock(self):
            # secretstorage answers whether the prompt was dismissed: False means it unlocked.
            self.locked = False
            return False

        def get_secret(self):
            assert not self.locked
            return b"peanuts"

    class Fake:
        class exceptions:
            class SecretStorageException(Exception):
                pass

        dbus_init = staticmethod(lambda: object())
        search_items = staticmethod(lambda connection, attrs: [Item()])

    monkeypatch.setitem(__import__("sys").modules, "secretstorage", Fake)
    assert mod.keyring_password() == b"peanuts"


def test_keyring_password_refuses_when_the_unlock_prompt_is_dismissed(monkeypatch):
    class Item:
        def is_locked(self):
            return True

        def unlock(self):
            return True

        def get_secret(self):
            raise AssertionError("a locked item must not be read")

    class Fake:
        class exceptions:
            class SecretStorageException(Exception):
                pass

        dbus_init = staticmethod(lambda: object())
        search_items = staticmethod(lambda connection, attrs: [Item()])

    monkeypatch.setitem(__import__("sys").modules, "secretstorage", Fake)
    with pytest.raises(mod.Refused, match="keyring"):
        mod.keyring_password()


INSTAGRAM = mod.SITES["instagram"]


def test_reads_instagram_cookies_and_not_facebooks(tmp_path):
    make_db(tmp_path / "c", {**IG_VALUES, "mid": "SECRETmid", "other": "x"}, host=".instagram.com")
    db = sqlite3.connect(tmp_path / "c")
    db.execute("INSERT INTO cookies SELECT '.facebook.com', 'xs', value, encrypted_value, expires_utc, '' FROM cookies WHERE name = 'sessionid'")
    db.commit()
    db.close()
    assert mod.read_cookies(tmp_path / "c", lambda: b"unused", INSTAGRAM) == {**IG_VALUES, "mid": "SECRETmid"}


def test_instagram_optional_cookies_may_be_missing(tmp_path):
    make_db(tmp_path / "c", IG_VALUES, host=".instagram.com")
    assert mod.read_cookies(tmp_path / "c", lambda: b"unused", INSTAGRAM) == IG_VALUES


def test_an_unusable_optional_cookie_is_left_out(tmp_path):
    make_db(tmp_path / "c", IG_VALUES, host=".instagram.com")
    make_db(tmp_path / "d", {"mid": "SECRETmid"}, host=".instagram.com", expires_utc=1)
    db = sqlite3.connect(tmp_path / "c")
    db.execute("ATTACH ? AS other", (str(tmp_path / "d"),))
    db.execute("INSERT INTO cookies SELECT * FROM other.cookies")
    db.commit()
    db.close()
    assert mod.read_cookies(tmp_path / "c", lambda: b"unused", INSTAGRAM) == IG_VALUES


@pytest.mark.parametrize("rows, kwargs, says", [
    ({"sessionid": "1", "ds_user_id": "2"}, {}, "csrftoken"),
    (IG_VALUES, {"expires_utc": 1}, "Instagram in Chromium"),
    (IG_VALUES, {"password": b"wrong", "prefix": b"v11"}, "decrypt"),
])
def test_refuses_bad_instagram_cookies(tmp_path, rows, kwargs, says):
    make_db(tmp_path / "c", rows, host=".instagram.com", **kwargs)
    with pytest.raises(mod.Refused, match=says) as e:
        mod.read_cookies(tmp_path / "c", lambda: b"peanuts", INSTAGRAM)
    assert "SECRET" not in str(e.value)


def test_facebook_cookies_are_no_instagram_login(tmp_path):
    make_db(tmp_path / "c", VALUES)
    with pytest.raises(mod.Refused, match="sessionid"):
        mod.read_cookies(tmp_path / "c", lambda: b"unused", INSTAGRAM)


def test_main_sends_instagrams_session(tmp_path, monkeypatch, capsys):
    make_db(tmp_path / "Default" / "Cookies", IG_VALUES, host=".instagram.com")
    phone = Phone(b"ok\n")
    run, commands = fake_adb(phone.port)
    monkeypatch.setattr(mod.subprocess, "run", run)
    monkeypatch.setattr(builtins, "input", lambda prompt: "012345")
    assert mod.main(["--site", "instagram", "--profile", str(tmp_path)]) == 0
    phone.close()
    assert [json.loads(line) for line in phone.lines] == [IG_VALUES]
    output = capsys.readouterr()
    assert "SECRET" not in output.out + output.err


def test_main_defaults_to_facebook(tmp_path, monkeypatch, capsys):
    make_db(tmp_path / "Default" / "Cookies", IG_VALUES, host=".instagram.com")
    run, commands = fake_adb()
    monkeypatch.setattr(mod.subprocess, "run", run)
    assert mod.main(["--profile", str(tmp_path)]) == 1
    assert "facebook.com" in capsys.readouterr().err
    assert not any("localabstract" in " ".join(c) for c in commands)


def test_an_unknown_site_is_refused(tmp_path):
    with pytest.raises(SystemExit):
        mod.main(["--site", "twitter", "--profile", str(tmp_path)])
