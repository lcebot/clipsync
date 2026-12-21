"""
ClipSync - the one entry point, of the packaged ClipSync.exe and from source alike.

One executable carries both programs, because they share the interpreter, the protocol modules and
the rules, and a second build would only duplicate all of that. Started plainly, which is what a
double click does, it opens the settings window. The scheduled task starts it with `--service`, and
then it runs the service and never imports tkinter.

    python launcher.py                 the settings window
    pythonw launcher.py --service      the service, with no console window
"""
import sys

from clipsync.config.paths import SERVICE_FLAG


def start():
    if SERVICE_FLAG in sys.argv[1:]:
        from clipsync.service.main import run
        run()
    else:
        from clipsync.ui.window import open_settings
        open_settings()


if __name__ == '__main__':
    start()
