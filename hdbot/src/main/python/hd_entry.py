# Starts the unchanged PC bot inside the Android app.
import os, sys, time, traceback


def run(home):
    os.environ["HDBOT_HOME"] = home
    os.makedirs(os.path.join(home, "hayday_bot.air"), exist_ok=True)
    os.chdir(home)
    try:
        import hayday_bot
        hayday_bot.main()
    except SystemExit:
        pass
    except BaseException:
        try:
            with open(os.path.join(home, "bot_log.txt"), "a", encoding="utf-8") as f:
                f.write(time.strftime("%H:%M:%S") + " [app] bot crashed:\n" + traceback.format_exc() + "\n")
        except Exception:
            pass
