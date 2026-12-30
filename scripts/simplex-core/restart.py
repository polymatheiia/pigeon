"""Replays SimplexSession.export on the Linux build of the core, with two throwaway profiles over the public servers.

The Android core is arm64 only, so no x86_64 emulator runs it. Take libsimplex.so from the Linux desktop package of the
version in fetch-simplex.sh (simplex-desktop-ubuntu-22_04-x86_64.deb, in opt/simplex/lib/app/resources), then:

    LD_LIBRARY_PATH=<resources> python3 -I restart.py <resources>/libsimplex.so <empty work directory>

The work directory is deleted first. scrub.py takes the same arguments.
"""
import ctypes as C, json, os, shutil, sys, time

lib_path, root = sys.argv[1], sys.argv[2]
lib = C.CDLL(lib_path, mode=C.RTLD_GLOBAL)
args = [b"pigeon", b"+RTS", b"-A64m", b"-H64m", b"-xn", None]
argv = (C.c_char_p * len(args))(*args)
argc = C.c_int(len(args) - 1)
pargv = C.cast(argv, C.POINTER(C.c_char_p))
lib.hs_init_with_rtsopts(C.byref(argc), C.byref(pargv))
for f in ("chat_migrate_init", "chat_send_cmd_retry", "chat_recv_msg_wait"):
    getattr(lib, f).restype = C.c_char_p

def say(*a):
    print(time.strftime("%T"), *a, flush=True)

class Profile:
    def __init__(self, name):
        self.dir = os.path.join(root, name)
        for d in ("files", "tmp", "assets/wallpapers"):
            os.makedirs(f"{self.dir}/{d}")
        self.ctrl = C.c_void_p()
        said = lib.chat_migrate_init(f"{self.dir}/sx".encode(), b"throwaway-key", b"yesUp", C.byref(self.ctrl))
        assert json.loads(said)["type"] == "ok", said
        self.waiting = []
        self.send("/_create user " + json.dumps({"profile": {"displayName": name, "fullName": ""}, "pastTimestamp": False}))
        self.paths()
        self.send("/_files_encrypt on")
        offered = self.send("/_operators")["conditions"]
        ids = [str(o["operatorId"]) for o in offered.get("serverOperators", []) if o.get("enabled")]
        if ids:
            self.send(f"/_accept_conditions {offered['currentConditions']['conditionsId']} {','.join(ids)}")
        self.send("/_start main=on")

    def paths(self, files="files", temp="tmp", assets="assets"):
        p = {"appFilesFolder": f"{self.dir}/{files}", "appTempFolder": f"{self.dir}/{temp}", "appAssetsFolder": f"{self.dir}/{assets}"}
        self.send("/set file paths " + json.dumps(p))

    def send(self, cmd):
        said = json.loads(lib.chat_send_cmd_retry(self.ctrl, cmd.encode(), 0))
        if "result" not in said:
            raise RuntimeError(f"{cmd.split()[0]}: {json.dumps(said)[:600]}")
        return said["result"]

    def await_(self, kind, match="", limit=90):
        end = time.time() + limit
        while time.time() < end:
            for e in self.waiting:
                if e["type"] == kind and match in json.dumps(e):
                    self.waiting.remove(e)
                    return e
            said = lib.chat_recv_msg_wait(self.ctrl, 500_000)
            if said:
                e = json.loads(said).get("result")
                if e:
                    self.waiting.append(e)
        raise AssertionError(f"no {kind} {match!r} within {limit}s; saw {[e['type'] for e in self.waiting][-12:]}")

    def text(self, chat, text):
        body = json.dumps([{"msgContent": {"type": "text", "text": text}, "mentions": {}}])
        return self.send(f"/_send {chat} json {body}")

    def export(self, n):
        work = f"work{n}"
        for d in ("none", "export-tmp", "no-assets/wallpapers"):
            os.makedirs(f"{self.dir}/{work}/{d}")
        say("stop:", self.send("/_stop")["type"])
        self.paths(f"{work}/none", f"{work}/export-tmp", f"{work}/no-assets")
        archive = f"{self.dir}/{work}/a.zip"
        got = self.send("/_db export " + json.dumps({"archivePath": archive, "disableCompression": False,
                                                      "parentTempDirectory": f"{self.dir}/{work}/export-tmp"}))
        assert not got.get("archiveErrors"), got
        say("export:", got["type"], os.path.getsize(archive), "bytes")
        return archive

    def resume(self):
        self.paths()
        say("start:", self.send("/_start main=on")["type"])

if __name__ == "__main__":
    shutil.rmtree(root, ignore_errors=True)
    a, b = Profile("alpha"), Profile("beta")
    link = a.send("/_connect 1")["connLinkInvitation"]["connFullLink"]
    b.send(f"/_connect 1 {link}")
    to_b = "@%d" % a.await_("contactConnected")["contact"]["contactId"]
    to_a = "@%d" % b.await_("contactConnected")["contact"]["contactId"]
    say("connected")
    a.text(to_b, "before one"); b.await_("newChatItems", "before one")
    b.text(to_a, "before two"); a.await_("newChatItems", "before two")
    say("messages before export: ok")

    for n in (1, 2, 3):
        say(f"--- round {n}")
        a.export(n)
        b.text(to_a, f"sent while stopped {n}")
        time.sleep(3)
        a.resume()
        a.await_("newChatItems", f"sent while stopped {n}")
        say("received what was sent while stopped: ok")
        a.text(to_b, f"after out {n}"); b.await_("newChatItems", f"after out {n}")
        b.text(to_a, f"after in {n}"); a.await_("newChatItems", f"after in {n}")
        say("both directions after restart: ok")
        history = json.dumps(a.send(f"/_get chat {to_b} count=100"))
        wanted = ["before one", "before two"] + [f"{w} {i}" for i in range(1, n + 1) for w in ("sent while stopped", "after out", "after in")]
        missing = [w for w in wanted if w not in history]
        assert not missing, missing
        say(f"history intact: {len(wanted)} messages")
    say("PASS")
    os._exit(0)
