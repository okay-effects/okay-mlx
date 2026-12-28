#!/bin/bash
# THE ROOM GATE UNDER LIGHT LOAD, on a running gateway with small models (default: next, 8091):
#  1 starved: four clients ask short questions without end; a heavy request (~10k tokens) must start all the same
#    (before 2026-12-28 it waited for the gate's end, OKAY_MLX_GATE_SECONDS, 300 s)
#  2 model:   while a heavy request for A waits, B is loaded; the heavy one must run on A
# The gate must bind: the room short of 5 x OKAY_MLX_RESERVE_GB beside four generations (said if it does not).
#   gate.sh [PORT] [A] [B] [seconds to wait] [1|2: that one alone]
exec python3 -I - "${1:-8091}" "${2:-mlx-community/Qwen3.5-4B-MLX-4bit}" "${3:-mlx-community/Qwen3-4B-4bit}" "${4:-75}" "${5:-12}" <<'P'
import json, sys, threading, time, urllib.request
port, A, B, most, parts = sys.argv[1], sys.argv[2], sys.argv[3], float(sys.argv[4]), sys.argv[5]
def http(path, body=None, client="gate", t=400):
    r = urllib.request.Request(f"http://127.0.0.1:{port}{path}", None if body is None else json.dumps(body).encode(),
        {"user-agent": client, "content-type": "application/json"})
    return json.load(urllib.request.urlopen(r, timeout=t))
def ask(client, text, n):
    try: return http("/v1/chat/completions", {"model": A, "max_tokens": n, "temperature": 0,
        "messages": [{"role": "user", "content": text}]}, client)
    except Exception as e: return str(e)
def go(f, *a): t = threading.Thread(target=f, args=a, daemon=True); t.start(); return t
status = lambda: http("/admin/status", t=20)
runs = lambda s, c: any(g["client"] == c for g in s["generations"])
def heavy(tag): return f"run {tag} {time.time()}. " + "the quick brown fox jumps over the lazy dog. " * 800 + "Say done."
def until(f, seconds):
    t = time.time()
    while time.time() - t < seconds:
        s = status()
        if f(s): return time.time() - t, s
        time.sleep(0.2)
    return None, status()
bad = 0
http("/admin/load", {"model": A})
def starved():
    global bad, stop
    stop = False
    def light(i):
        k = 0
        while not stop: k += 1; ask("gate-light", f"Write a story about the number {i}{k}.", 150)
    ls = [go(light, i) for i in range(4)]
    until(lambda s: s["running"] >= 3, 30)
    h = go(ask, "gate-heavy", heavy(1), 4)
    time.sleep(1.5); s = status()
    if runs(s, "gate-heavy"): print("1 starved: SKIPPED, the gate does not bind: room %.1f GB" % (s["memory_room_bytes"] / 1e9))
    else:
        at, _ = until(lambda s: runs(s, "gate-heavy") or not h.is_alive(), most)
        bad += at is None
        print("1 starved:", f"ok, the heavy request started after {at + 1.5:.1f} s" if at is not None else f"BAD, still waiting after {most:.0f} s")
    stop = True
    http("/admin/cancel", {})
    for t in ls + [h]: t.join(60)
def model():
    global bad
    wrong = seen = 0
    for i in range(4):
        http("/admin/load", {"model": A})
        for k in range(4): go(ask, "gate-first", f"Write a long story, number {i}{k}.", 200)   # each wants its reserve
        until(lambda s: s["running"] == 4, 20)
        # it waits for the room, then B is asked for; both look again each second, who is first depends on the offset
        h = go(ask, "gate-heavy", heavy(i), 60); time.sleep([0.85, 0.2][i % 2])
        sw = go(http, "/admin/load", {"model": B}); time.sleep(0.3)
        if runs(status(), "gate-heavy"): print("2 model: the gate does not bind"); http("/admin/cancel", {}); h.join(60); sw.join(60); continue
        _, s = until(lambda s: runs(s, "gate-heavy") and s["loaded"], 60)
        if runs(s, "gate-heavy"): seen += 1; wrong += s["loaded"]["model"] != A
        http("/admin/cancel", {}); h.join(60); sw.join(60)
    bad += wrong > 0 or seen == 0
    print(f"2 model: {'BAD' if wrong or not seen else 'ok'}, {wrong} of {seen} heavy requests ran on another model than the one named")
if "1" in parts: starved()
if "2" in parts: model()
http("/admin/unload", {"force": True})
sys.exit(1 if bad else 0)
P
