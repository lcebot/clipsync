"""
ClipSync - the edge between the program and Windows, whose tools and clipboard have encodings of their own.

Inside ClipSync there is one encoding: every text is one that UTF-8 can hold, and every file and frame
is UTF-8 without a byte order mark. Nothing in there tries another. What Windows says in another
encoding is turned into such a text here, and what it wants in another one is turned into that here, so
no other module names one.
"""
import os
import subprocess


# -- UTF-16, which the clipboard and file names are in --
def whole_characters(text: str) -> str:
    """`text` with half a surrogate pair replaced. A program that cuts by UTF-16 unit leaves one behind, a
    file name may hold one as well, and UTF-8 has no bytes for it, so nothing around it could travel."""
    return text.encode('utf-16-le', 'surrogatepass').decode('utf-16-le', 'replace')


def wide(text: str) -> bytes:
    """`text` as a null-terminated wide string in memory. Half a surrogate pair stays as it is, because a
    file whose name holds one is found by that name only."""
    return (text + '\0').encode('utf-16-le', 'surrogatepass')


# -- the code page of the console, which command line tools write in --
def run_tool(args, env=None) -> subprocess.CompletedProcess:
    """
    Run a command line tool without a console window, whatever its exit code.

    Its output is read in the OEM code page, which is what a tool writes in. That is another one than
    Python's default, the ANSI code page, on most Windows installations with a Latin alphabet. A byte that
    has no meaning there costs one character, not the message.
    """
    return subprocess.run(args, capture_output=True, encoding='oem', errors='replace', env=env,
                          creationflags=subprocess.CREATE_NO_WINDOW)


def run_powershell(script: str, variables: dict) -> subprocess.CompletedProcess:
    """
    Run a PowerShell snippet, passing values into it through the environment.

    Nothing here interpolates a path or a number into the script text, and that is the whole reason
    this function exists. ClipSync lives wherever the user unpacked it, and a folder called `it's
    here`, or one holding a `$`, a backtick or a `"`, is pasted straight into a shell that reads all
    four of those. `$env:NAME` is the one form PowerShell does not re-parse.
    """
    return run_tool(['powershell', '-NoProfile', '-NonInteractive', '-Command', script], {**os.environ, **variables})


def complaint(result: subprocess.CompletedProcess, otherwise: str) -> str:
    """What a tool that failed said about it, or `otherwise`. Some print the reason to stdout."""
    return result.stderr.strip() or result.stdout.strip() or otherwise
