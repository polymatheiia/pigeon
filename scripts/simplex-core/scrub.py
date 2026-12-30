"""Replays SimplexBackup.scrub and a restore on the Linux core. Usage as restart.py."""
import os
import runpy

globals().update(runpy.run_path(os.path.join(os.path.dirname(os.path.abspath(__file__)), "restart.py")))
lib.chat_close_store.restype = C.c_char_p

class Bare(Profile):
    """A controller with no profile made by us: the scratch and restored databases."""
    def __init__(self, name, key):
        self.dir = os.path.join(root, name)
        for d in ("files", "tmp", "assets/wallpapers"):
            os.makedirs(f"{self.dir}/{d}", exist_ok=True)
        self.ctrl = C.c_void_p()
        said = lib.chat_migrate_init(f"{self.dir}/sx".encode(), key.encode(), b"yesUp", C.byref(self.ctrl))
        assert json.loads(said)["type"] == "ok", said
        self.waiting = []
        self.paths()
    def close(self):
        lib.chat_close_store(self.ctrl)

def load(name, archive):
    first = Bare(name, "some-other-key")
    got = first.send("/_db import " + json.dumps({"archivePath": archive, "parentTempDirectory": f"{first.dir}/tmp"}))
    assert not got.get("archiveErrors"), got
    first.close()
    core = Bare(name, "throwaway-key")
    core.send("/_files_encrypt on")
    config = core.send("/network")["networkConfig"]
    core.send("/_network " + json.dumps({**config, "socksProxy": ":1", "socksMode": "always"}))
    say("main=off:", core.send("/_start main=off")["type"])
    return core, config

def items(core, page=3):
    out, before = [], ""
    while True:
        got = core.send(f"/_get items {before}count={page}")["chatItems"]
        if not got:
            return out
        out += got
        before = f"before={got[0]['chatItem']['meta']['itemId']} "

def texts(entries):
    return [e["chatItem"]["meta"]["itemText"] for e in entries]

shutil.rmtree(root, ignore_errors=True)
a, b = Profile("alpha"), Profile("beta")
link = a.send("/_connect 1")["connLinkInvitation"]["connFullLink"]
b.send(f"/_connect 1 {link}")
ida = a.await_("contactConnected")["contact"]["contactId"]
idb = b.await_("contactConnected")["contact"]["contactId"]
to_b, to_a = f"@{ida}", f"@{idb}"
say("connected")
a.text(to_b, "keep one"); b.await_("newChatItems", "keep one")
b.text(to_a, "keep two"); a.await_("newChatItems", "keep two")
for p, c in ((a, to_b), (b, to_a)):
    p.send(f"/_set prefs {c} " + json.dumps({"timedMessages": {"allow": "yes"}}))
time.sleep(5)
body = json.dumps([{"msgContent": {"type": "text", "text": "vanishing secret"}, "mentions": {}}])
sent = a.send(f"/_send {to_b} live=off ttl=86400 json {body}")
timed_id = sent["chatItems"][0]["chatItem"]["meta"]["itemId"]
assert sent["chatItems"][0]["chatItem"]["meta"].get("itemTimed"), "the message is not a disappearing one"
b.await_("newChatItems", "vanishing secret")
reply = json.dumps([{"msgContent": {"type": "text", "text": "reply to it"}, "quotedItemId": timed_id, "mentions": {}}])
a.send(f"/_send {to_b} json {reply}"); b.await_("newChatItems", "reply to it")
a.text(to_b, "keep three"); b.await_("newChatItems", "keep three")
live = a.export(1)
a.resume()

sx, _ = load("scratch", live)
assert len(sx.send("/users")["users"]) == 1
sx.send("/u")
found = items(sx)
say("read", len(found), "items:", texts(found))
gone = {e["chatItem"]["meta"]["itemId"]: e for e in found if e["chatItem"]["meta"].get("itemTimed")}
for e in found:
    q = e["chatItem"].get("quotedItem")
    if q and (q.get("itemId") in gone or not q.get("itemId")):
        gone[e["chatItem"]["meta"]["itemId"]] = e
for i, e in gone.items():
    info = e["chatInfo"]
    assert info["type"] == "direct", info["type"]
    say("delete:", sx.send(f"/_delete item @{info['contact']['contactId']} {i} internal")["type"])
left = texts(items(sx))
assert not any(e["chatItem"]["meta"].get("itemTimed") for e in items(sx))
assert "vanishing secret" not in left and "reply to it" not in left and all(w in left for w in ("keep one", "keep two", "keep three")), left
sx.send("/_stop")
os.makedirs(f"{sx.dir}/out")
clean = f"{sx.dir}/out/clean.zip"
got = sx.send("/_db export " + json.dumps({"archivePath": clean, "disableCompression": False, "parentTempDirectory": f"{sx.dir}/tmp"}))
assert not got.get("archiveErrors"), got
sx.close()
say("scrubbed export: ok, left", left)

# The phone is lost: the old one stops for good, and the scrubbed copy is restored.
a.send("/_stop")
r, config = load("restored", clean)
assert texts(items(r)) == left, texts(items(r))
say("restored history reads: ok")
r.send("/_stop")
r.send("/_network " + json.dumps(config))
say("main=on:", r.send("/_start main=on")["type"])
end = time.time() + 60
while time.time() < end:
    said = lib.chat_recv_msg_wait(r.ctrl, 500_000)
    if said and "contactRatchetSync" in said.decode():
        say("sync asked:", r.send(f"/_sync {to_b}")["type"])
        break
    if time.time() > end - 40:
        break
try:
    r.text(to_b, "from the new phone"); b.await_("newChatItems", "from the new phone", 40)
    b.text(to_a, "to the new phone"); r.await_("newChatItems", "to the new phone", 40)
    say("both directions after restore: ok")
except Exception as e:
    say("after restore, first try failed:", str(e)[:300])
    say("sync:", r.send(f"/_sync {to_b}")["type"]); time.sleep(20)
    r.text(to_b, "second try out"); b.await_("newChatItems", "second try out", 60)
    b.text(to_a, "second try in"); r.await_("newChatItems", "second try in", 60)
    say("both directions after /_sync: ok")
say("DONE")
os._exit(0)
