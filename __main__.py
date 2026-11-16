"""Development server:  python -m studyapp   (use a real WSGI server in production)."""
import logging, os
from socketserver import ThreadingMixIn
from wsgiref.simple_server import WSGIRequestHandler, WSGIServer, make_server
from .api import make_app

class Threaded(ThreadingMixIn, WSGIServer):
    daemon_threads = True

class Quiet(WSGIRequestHandler):
    def log_message(self, *a): logging.getLogger("studyapp.access").info(*a)

if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    host, port = os.environ.get("HOST", "127.0.0.1"), int(os.environ.get("PORT", "8000"))
    srv = make_server(host, port, make_app(), server_class=Threaded, handler_class=Quiet)
    print(f"Smart Study backend on http://{host}:{port}")
    srv.serve_forever()
