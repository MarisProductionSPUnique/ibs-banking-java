# IBS / EIMP Training Terminal

On a Linux machine with Python 3 and standard coreutils, extract the ZIP, open
the training-terminal folder in a terminal and run `python3 server.py`.
Open http://127.0.0.1:8787 on that same machine. Stop with Ctrl+C.

Choose IBS or EIMP, then choose the Apache web tier or Tomcat application
tier. Use **Find errors** on each tier and correlate the request ID across the
two logs. Try `help` for the supported read-only commands.

The app runs Linux subprocesses against bundled fictional logs. Each
application and server tier has its own log directory. This local training
build uses one Python server and does not connect to live Apache, Tomcat,
Render, or remote hosts.
