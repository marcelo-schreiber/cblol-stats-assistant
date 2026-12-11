#!/usr/bin/env python3
"""Fake OpenAI-compatible LLM, to test the app end to end without spending credit.

On the call that asks for the SQL, it returns the text of the user's last question as the SQL:
whoever asks picks the SQL, as if a prompt injection had worked. On the call that writes the
answer, it returns a fixed text. Only listens on the given address; never touches the network.

    scripts/fake-llm.py [port] [address]       # default: 18089 0.0.0.0
    docker run ... --add-host host.docker.internal:host-gateway \\
      -e LLM_BASE_URL=http://host.docker.internal:18089 -e LLM_API_KEY=fake cblolz:dev
    curl -H 'Content-Type: application/json' -d '{"question":"SELECT 1"}' localhost:8080/api/ask
"""

import json
import os
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

# Markers in the app's prompts, which are in Portuguese.
QUESTION_MARK = "Pergunta:"
ANSWER_MARK = "SQL executado:"


def question_of(messages):
    """The user's question (the message that starts with "Pergunta:"); on the app's retries, the
    same SQL again, like a persistent prompt injection."""
    texts = []
    for message in messages:
        if message.get("role") == "user":
            content = message.get("content")
            if isinstance(content, list):
                content = " ".join(part.get("text", "") for part in content)
            texts.append(content or "")
    for text in texts:
        if text.startswith(QUESTION_MARK):
            return text[len(QUESTION_MARK):].strip()
    return texts[-1].strip() if texts else ""


class Handler(BaseHTTPRequestHandler):
    # The app's HTTP client reuses connections.
    protocol_version = "HTTP/1.1"

    def do_POST(self):
        raw = self.body() or b"{}"
        if os.environ.get("FAKE_LLM_DUMP"):
            with open(os.environ["FAKE_LLM_DUMP"], "wb") as dump:
                dump.write(raw)
        request = json.loads(raw)
        messages = request.get("messages", [])
        # The call that writes the answer carries the executed SQL; the one asking for SQL does not.
        writes_answer = any(ANSWER_MARK in str(m.get("content")) for m in messages)
        if not writes_answer:
            sql = question_of(messages)
            content = json.dumps({"sql": sql, "assumptions": [], "cannot_answer": None})
        else:
            content = "Fake LLM answer."
        body = json.dumps(
            {
                "id": "fake",
                "object": "chat.completion",
                "created": 0,
                "model": request.get("model", "fake"),
                "choices": [
                    {"index": 0, "message": {"role": "assistant", "content": content}, "finish_reason": "stop"}
                ],
                "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2},
            }
        ).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def body(self):
        if "chunked" in self.headers.get("Transfer-Encoding", ""):
            # The app's HTTP client sends the body in chunks, without Content-Length.
            raw = b""
            while True:
                size = int(self.rfile.readline().split(b";")[0].strip() or b"0", 16)
                if size == 0:
                    self.rfile.readline()
                    return raw
                raw += self.rfile.read(size)
                self.rfile.readline()
        return self.rfile.read(int(self.headers.get("Content-Length", "0")))

    def log_message(self, format, *args):
        sys.stderr.write("fake-llm: " + format % args + "\n")


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 18089
    host = sys.argv[2] if len(sys.argv) > 2 else "0.0.0.0"
    ThreadingHTTPServer((host, port), Handler).serve_forever()
