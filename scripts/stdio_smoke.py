#!/usr/bin/env python3
"""Start the packaged JAR on STDIO and check that stdout carries only JSON-RPC frames.

Usage: python3 scripts/stdio_smoke.py target/shadowfork-mcp-0.1.0.jar
"""
import json
import subprocess
import sys
import threading

TOOLS = {"ingest_traffic", "fork_sandbox", "run_replay", "analyze_diff", "generate_regression_test", "teardown_sandbox"}

server = subprocess.Popen(["java", "-jar", sys.argv[1], "--spring.profiles.active=stdio"],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
watchdog = threading.Timer(60, server.kill)
watchdog.daemon = True
watchdog.start()  # a hung server fails the check instead of blocking it


def send(message):
    server.stdin.write(json.dumps({"jsonrpc": "2.0", **message}) + "\n")
    server.stdin.flush()


def receive(request_id):
    for line in server.stdout:
        frame = json.loads(line)  # raises if anything but JSON reached stdout
        assert frame["jsonrpc"] == "2.0", line
        if frame.get("id") == request_id:
            return frame["result"]
    raise SystemExit("server closed stdout before answering")


send({"id": 1, "method": "initialize", "params": {
    "protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "smoke", "version": "1"}}})
info = receive(1)["serverInfo"]
send({"method": "notifications/initialized"})
send({"id": 2, "method": "tools/list"})
tools = {tool["name"] for tool in receive(2)["tools"]}
assert tools == TOOLS, tools
send({"id": 3, "method": "resources/templates/list"})
templates = receive(3)["resourceTemplates"]
assert len(templates) == 2, templates
send({"id": 4, "method": "tools/call", "params": {
    "name": "ingest_traffic", "arguments": {"content": '{"path":"/x"}'}}})
assert not receive(4).get("isError")

server.stdin.close()
for line in server.stdout:
    json.loads(line)
server.wait(timeout=20)
print(f"OK: {info['name']} {info['version']}, {len(tools)} tools, {len(templates)} resources, clean stdout, "
      f"exit {server.returncode}")
