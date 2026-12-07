"""Production entry point for the BlindSight gateway.

    gunicorn --workers 1 --threads 8 --bind 0.0.0.0:5000 wsgi:app

ONE WORKER, AND THAT IS NOT A DEFAULT TO RAISE. The gateway keeps state in process
memory: the last vision description, the frame timestamp, MIC_LOCK serialising
overlapping microphone requests, ASSISTANT_LOCK keeping one conversation at a time,
and the hourly TTL sweeper thread. With several workers each gets its own copy, so
the locks stop locking, a frame stored by one worker is invisible to the next, and
every worker starts its own microphone listener fighting over the same device.
Threads share that memory, which is what the --threads flag is for.

Running `python server.py` instead uses Flask's own development server. It works
and is what the quick-start describes, but it is not what Flask recommends for a
service a blind pedestrian depends on, and requirements.txt has declared gunicorn
for a long time without anything invoking it.
"""

from __future__ import annotations

import os
import sys
from pathlib import Path

# Importable however gunicorn is started: from edge_server/, or from the repository
# root with the module path `edge_server.wsgi:app`.
SERVER_DIR = Path(__file__).resolve().parent
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

import server  # the sys.path insertion above has to run first

# Both of these used to happen only inside server.py's `__main__` block, which
# gunicorn never executes. Without them a gunicorn deployment starts silently
# open and silently deaf.
server.announce_access_policy()
server.start_voice_listener()

app = server.app
# gunicorn's conventional name, so `wsgi:application` works too.
application = app

if __name__ == "__main__":
    # Lets `python wsgi.py` behave like `python server.py` for a bench test.
    port = int(os.getenv("PORT", "5000"))
    print(f"Starting BlindSight AI Gateway on http://0.0.0.0:{port}")
    app.run(host="0.0.0.0", port=port, debug=False)
