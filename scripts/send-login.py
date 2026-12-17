#!/usr/bin/env python3
"""Hand Chromium's Facebook or Instagram session to the app on the phone, over adb.

Choose "From a computer" on the phone, close Chromium, then run this and type
the code the phone shows. Pass --site instagram for Instagram. No cookie value
is printed or written anywhere.
"""

import argparse
import hashlib
import ipaddress
import json
import os
import re
import socket
import sqlite3
import subprocess
import sys
import time
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path

from cryptography.hazmat.primitives import padding
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes



@dataclass(frozen=True)
class Site:
    """A site whose session can be handed over: its cookies' host and names."""

    label: str
    host: str
    required: tuple[str, ...]
    # Sent when Chromium has them, and left out when it has not: they only make
    # the session look like the browser's.
    optional: tuple[str, ...] = ()


SITES = {
    "facebook": Site("Facebook", ".facebook.com", ("c_user", "xs", "datr")),
    "instagram": Site("Instagram", ".instagram.com", ("sessionid", "csrftoken", "ds_user_id"), ("mid", "ig_did")),
}
FACEBOOK = SITES["facebook"]
HOST = FACEBOOK.host
NAMES = FACEBOOK.required
TAILSCALE = ipaddress.ip_network("100.64.0.0/10")


class Refused(Exception):
    """A reason to stop. The message is safe to print."""


def chromium_running(profile: Path) -> bool:
    """Whether the profile's lock names a process that is alive."""
    try:
        pid = int(os.readlink(profile / "SingletonLock").rsplit("-", 1)[1])
        os.kill(pid, 0)
    except PermissionError:
        return True
    except (OSError, ValueError, IndexError):
        return False
    return True


def devices(devices_l: str) -> dict[str, list[str]]:
    """`adb devices -l` as serial -> [state, details...]."""
    lines = (line.split() for line in devices_l.splitlines() if not line.startswith(("List of", "*")))
    return {fields[0]: fields[1:] for fields in lines if len(fields) > 1}


def check_device(serial: str, devices_l: str, run=subprocess.run) -> None:
    """Refuse a device that adb would reach over an unencrypted link."""
    fields = devices(devices_l).get(serial)
    if fields is None or fields[0] != "device":
        raise Refused(f"{serial} is not connected and authorized (see adb devices).")
    if any(field.startswith("usb:") for field in fields) or serial.startswith("emulator-"):
        return
    host = serial.rpartition(":")[0]
    try:
        tailscale = ipaddress.ip_address(host) in TAILSCALE
    except ValueError:
        tailscale = False
    if tailscale:
        route = run(["ip", "route", "get", host], capture_output=True, text=True, check=True).stdout
        if re.search(r"\bdev tailscale0(\s|$)", route):
            return
    raise Refused(f"adb to {serial} is not encrypted. Use USB or the phone's Tailscale address.")


def pick_device(serial: str | None, devices_l: str) -> str:
    if serial:
        return serial
    ready = [name for name, fields in devices(devices_l).items() if fields[0] == "device"]
    if not ready:
        raise Refused("No device is connected (see adb devices).")
    if len(ready) > 1:
        raise Refused(f"Several devices are connected. Name one with --serial: {', '.join(ready)}")
    return ready[0]


def decrypt(blob: bytes, password: bytes, version: int, host: str = HOST) -> str:
    """Undo Chromium's Linux cookie encryption. Raises ValueError on a wrong key."""
    key = hashlib.pbkdf2_hmac("sha1", password, b"saltysalt", 1, 16)
    aes = Cipher(algorithms.AES(key), modes.CBC(b" " * 16)).decryptor()
    pad = padding.PKCS7(128).unpadder()
    plain = pad.update(aes.update(blob) + aes.finalize()) + pad.finalize()
    if version >= 24:
        if plain[:32] != hashlib.sha256(host.encode()).digest():
            raise ValueError("host hash mismatch")
        plain = plain[32:]
    return plain.decode()


def read_cookies(db: Path, keyring_password: Callable[[], bytes], site: Site = FACEBOOK) -> dict[str, str]:
    """The site's session cookies, decrypted. The database is opened read-only."""
    names = site.required + site.optional
    try:
        connection = sqlite3.connect(db.resolve().as_uri() + "?mode=ro", uri=True)
        try:
            version = int(connection.execute("SELECT value FROM meta WHERE key = 'version'").fetchone()[0])
            rows = connection.execute(
                "SELECT name, encrypted_value, expires_utc FROM cookies "
                # A frame on another site keeps its own, partitioned cookies under the same names.
                f"WHERE host_key = ? AND top_frame_site_key = '' AND name IN ({','.join('?' * len(names))})",
                (site.host, *names),
            ).fetchall()
        finally:
            connection.close()
    except (sqlite3.Error, TypeError, ValueError):
        raise Refused(f"Could not read the cookie database at {db}.") from None

    now = (time.time() + 11_644_473_600) * 1_000_000  # microseconds from 1601
    found = {name: (blob, expires) for name, blob, expires in rows}
    missing = [name for name in site.required if name not in found]
    if missing:
        raise Refused(f"Chromium has no {', '.join(missing)} cookie for {site.host.lstrip('.')}. Log in there first.")

    cookies, from_keyring = {}, None
    for name in names:
        if name not in found:
            continue
        blob, expires = found[name]
        required = name in site.required
        if expires and expires < now:
            if required:
                raise Refused(f"The {name} cookie has expired. Log in to {site.label} in Chromium again.")
            continue
        prefix = blob[:3]
        if prefix == b"v10":
            password = b"peanuts"
        elif prefix == b"v11":
            from_keyring = from_keyring or keyring_password()
            password = from_keyring
        elif required:
            raise Refused(f"Could not decrypt the {name} cookie: unknown format.")
        else:
            continue
        try:
            cookies[name] = decrypt(blob[3:], password, version, site.host)
        except ValueError:
            if required:
                raise Refused(f"Could not decrypt the {name} cookie.") from None
    return cookies


def keyring_password() -> bytes:
    import secretstorage

    try:
        connection = secretstorage.dbus_init()
        for item in secretstorage.search_items(connection, {"application": "chromium"}):
            if item.is_locked() and item.unlock():
                break
            return item.get_secret()
    except secretstorage.exceptions.SecretStorageException:
        pass
    raise Refused("Could not get Chromium's key from the keyring. Is it unlocked?")


def send(code: str, cookies: dict[str, str], serial: str, run=subprocess.run) -> None:
    """Send the cookies to the socket named after the code, through a forward that is removed again."""
    if not re.fullmatch(r"[0-9]{6}", code):
        raise Refused("The code is 6 digits, as shown on the phone.")
    adb = ["adb", "-s", serial, "forward"]
    target = f"localabstract:um-login-{code}"
    try:
        port = int(run([*adb, "tcp:0", target], capture_output=True, text=True, check=True).stdout)
    except subprocess.CalledProcessError as error:
        raise Refused(f"adb could not set up the forward: {(error.stderr or '').strip() or error}") from None
    try:
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=30) as connection:
                connection.sendall(json.dumps(cookies).encode() + b"\n")
                with connection.makefile("rb") as stream:
                    reply = stream.readline(1024).decode(errors="replace").strip()
        except TimeoutError:
            raise Refused("The phone did not answer. Look at its screen.") from None
        except OSError:
            reply = ""
    finally:
        # A failed cleanup must not hide what the phone said, so report it and carry on.
        removal = run([*adb, "--remove", f"tcp:{port}"], capture_output=True, text=True)
        if removal.returncode != 0:
            print(f"Warning: could not remove the adb forward tcp:{port}: {(removal.stderr or '').strip()}", file=sys.stderr)
    if not reply:
        raise Refused("The phone closed the connection: nothing is listening for that code.")
    if reply != "ok":
        raise Refused(f"The phone said: {reply}")
    print("Sent. The phone shows the result.")


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--serial", help="adb device, needed when several are connected")
    parser.add_argument("--site", choices=sorted(SITES), default="facebook", help="whose session to send (default facebook)")
    parser.add_argument("--profile", type=Path, default=Path.home() / ".config/chromium", help="Chromium's data directory")
    args = parser.parse_args(argv)
    try:
        if chromium_running(args.profile):
            raise Refused("Close Chromium first, then run this again.")
        listing = subprocess.run(["adb", "devices", "-l"], capture_output=True, text=True, check=True).stdout
        serial = pick_device(args.serial, listing)
        check_device(serial, listing, subprocess.run)
        cookies = read_cookies(args.profile / "Default" / "Cookies", keyring_password, SITES[args.site])
        send(input("Code shown on the phone: ").strip(), cookies, serial, subprocess.run)
    except Refused as refused:
        print(refused, file=sys.stderr)
        return 1
    except (OSError, subprocess.CalledProcessError) as failed:
        # Commands carry no cookie value, so naming the failure is safe.
        print(f"Stopped: {failed}", file=sys.stderr)
        return 1
    except (KeyboardInterrupt, EOFError):
        print("\nStopped.", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
