# Keeps the Hay Day bot running: starts it, and if it ever stops or crashes, starts it again.
# stop_bot.bat creates "stop.flag" - then the guard stops too.
import os, sys, time, subprocess

HERE = os.path.dirname(os.path.abspath(__file__))
FLAG = os.path.join(HERE, "stop.flag")
LOG = os.path.join(HERE, "bot_log.txt")
PY = sys.executable.replace("pythonw.exe", "python.exe")
if not os.path.exists(PY):
    PY = sys.executable


def log(msg):
    with open(LOG, "a", encoding="utf-8") as f:
        f.write(time.strftime("%H:%M:%S") + " [guard] " + msg + "\n")


open(os.path.join(HERE, "guard.pid"), "w").write(str(os.getpid()))
if os.path.exists(FLAG):
    os.remove(FLAG)
log("guard started - the bot will be restarted automatically if it stops")
fails = 0
while not os.path.exists(FLAG):
    t0 = time.time()
    with open(os.path.join(HERE, "bot_console.txt"), "w", encoding="utf-8", errors="replace") as con:
        p = subprocess.Popen([PY, "-u", os.path.join(HERE, "hayday_bot.air", "hayday_bot.py")],
                             cwd=HERE, stdout=con, stderr=con, creationflags=0x08000000)   # no window
        open(os.path.join(HERE, "bot.pid"), "w").write(str(p.pid))
        while p.poll() is None:
            if os.path.exists(FLAG):
                p.kill()
                break
            time.sleep(2)
    if os.path.exists(FLAG):
        break
    fails = fails + 1 if time.time() - t0 < 60 else 0
    wait = 3 if p.returncode == 5 else min(60, 5 * (fails + 1))   # 5 = planned fresh restart
    log("bot stopped (exit code %s) - restarting in %d s" % (p.returncode, wait))
    time.sleep(wait)
log("guard stopped (stop_bot.bat)")
