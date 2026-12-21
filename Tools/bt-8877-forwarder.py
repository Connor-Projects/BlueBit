"""TCP forwarder: 127.0.0.1:8877 -> [::1]:8877

The Bumble HCI bridge binds IPv6 loopback only, but the Android emulator's
-packet-streamer-endpoint localhost:8877 dials IPv4. This bridges the gap.
"""
import socket
import threading

LISTEN = ("127.0.0.1", 8877)
TARGET = ("::1", 8877)


def pipe(src, dst):
    try:
        while True:
            data = src.recv(65536)
            if not data:
                break
            dst.sendall(data)
    except OSError:
        pass
    finally:
        for s in (src, dst):
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass


def handle(client):
    try:
        upstream = socket.create_connection(TARGET)
    except OSError:
        client.close()
        return
    threading.Thread(target=pipe, args=(client, upstream), daemon=True).start()
    pipe(upstream, client)


def main():
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(LISTEN)
    srv.listen(16)
    print(f"forwarding {LISTEN[0]}:{LISTEN[1]} -> [{TARGET[0]}]:{TARGET[1]}", flush=True)
    while True:
        client, _ = srv.accept()
        threading.Thread(target=handle, args=(client,), daemon=True).start()


if __name__ == "__main__":
    main()
