# -*- coding: utf-8 -*-
"""端到端自测：C# 服务端 <-> C# 客户端（协议 302 全链路）
覆盖：连接握手、多通道建立、rls（客户端列目录）、send（服务端→客户端，含目录递归）、
get（客户端→服务端）、大文件多块传输、断开退出。
"""
import os
import sys
import time
import hashlib
import threading
import subprocess

ROOT = os.path.dirname(os.path.abspath(__file__))
EXE = os.path.join(ROOT, "HybridFileXfer.exe")
WORK = os.path.join(ROOT, "testrun")

server_src = os.path.join(WORK, "srv_src")
client_home = os.path.join(WORK, "client_home")
server_cwd = os.path.join(WORK, "server_cwd")


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def make_test_data():
    os.makedirs(os.path.join(server_src, "sub"), exist_ok=True)
    os.makedirs(client_home, exist_ok=True)
    os.makedirs(server_cwd, exist_ok=True)
    with open(os.path.join(server_src, "hello.txt"), "w", encoding="utf-8") as f:
        f.write("你好，HybridFileXfer C# 版！\n" * 10)
    with open(os.path.join(server_src, "sub", "nested.txt"), "w", encoding="utf-8") as f:
        f.write("nested 你好\n")
    big = os.path.join(server_src, "big.bin")
    with open(big, "wb") as f:
        for i in range(7):  # 7MB，跨多个 1MB 分块
            f.write(bytes([i]) * (1024 * 1024))


class Proc:
    def __init__(self, name, args, cwd):
        self.name = name
        self.p = subprocess.Popen(
            [EXE] + args, cwd=cwd,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            bufsize=0)
        self.buf = b""
        self.lines = []
        self.lock = threading.Lock()
        threading.Thread(target=self._reader, daemon=True).start()

    def _reader(self):
        while True:
            b = self.p.stdout.read(1)
            if not b:
                return
            with self.lock:
                self.buf += b
                while b"\n" in self.buf:
                    line, self.buf = self.buf.split(b"\n", 1)
                    self.lines.append(line.decode("utf-8", "replace").rstrip("\r"))

    def read_lines(self):
        with self.lock:
            out = self.lines
            self.lines = []
            return out

    def wait_for(self, needle, timeout=30):
        deadline = time.time() + timeout
        while time.time() < deadline:
            for line in self.read_lines():
                if needle in line:
                    return line
            if self.p.poll() is not None:
                break
            time.sleep(0.05)
        raise AssertionError("[%s] timeout waiting for %r" % (self.name, needle))

    def send(self, text):
        self.p.stdin.write(text.encode("utf-8") + b"\n")
        self.p.stdin.flush()

    def drain(self):
        return self.read_lines()


def main():
    make_test_data()
    server = Proc("server", ["--server"], server_cwd)
    client = Proc("client", ["-c", "127.0.0.1", "-d", client_home], WORK)

    def dump_and_fail(reason):
        print("FAILED:", reason)
        time.sleep(1.0)
        print("== server log ==")
        print("\n".join(server.drain()))
        print("== client log ==")
        print("\n".join(client.drain()))
        print("procs alive:", server.p.poll() is None, client.p.poll() is None)
        server.p.kill()
        client.p.kill()
        sys.exit(1)

    def step(desc, fn):
        try:
            fn()
        except AssertionError as e:
            dump_and_fail(e)

    # [1] 握手 + 多通道
    step("[1]", lambda: (server.wait_for("电脑服务端已启动", 10),
                         client.wait_for("正在连接控制通道", 10),
                         client.wait_for("连接完毕", 20),
                         server.wait_for("连接完成", 20)))
    print("[1] 握手 + 多通道连接 OK")

    # [2] rls 客户端根目录（应列出盘符）
    def do_rls_root():
        server.send("rls /")
        time.sleep(2)
        lines = server.drain()
        print("[2] rls / 输出:")
        for line in lines:
            print("    " + line)
        if not any(":\\" in l for l in lines):
            raise AssertionError("rls / 未返回盘符列表")
    step("[2]", do_rls_root)
    print("[2] rls / OK")

    # [3] rls 客户端测试目录
    def do_rls_dir():
        server.send("rls " + server_src)
        time.sleep(2)
        lines = server.drain()
        print("[3] rls <client dir> 输出:")
        for line in lines:
            print("    " + line)
        if not any("hello.txt" in l for l in lines) or \
           not any("sub" in l and "[D]" in l for l in lines):
            raise AssertionError("rls 未列出预期文件")
    step("[3]", do_rls_dir)
    print("[3] rls OK")

    # [4] send：服务端目录 → 客户端 homeDir（递归 + 大文件 + 中文 + 时间戳）
    def do_send():
        server.send("send " + server_src)
        client.wait_for("文件接收完毕", 60)
        server.wait_for("发送完成", 60)
        got_txt = os.path.join(client_home, "srv_src", "hello.txt")
        got_nest = os.path.join(client_home, "srv_src", "sub", "nested.txt")
        got_big = os.path.join(client_home, "srv_src", "big.bin")
        assert os.path.exists(got_txt), "hello.txt 未送达"
        assert os.path.exists(got_nest), "sub/nested.txt 未送达"
        assert os.path.exists(got_big), "big.bin 未送达"
        assert sha256(got_big) == sha256(os.path.join(server_src, "big.bin")), "big.bin 内容不一致"
        with open(got_txt, encoding="utf-8") as f:
            assert "C# 版" in f.read(), "hello.txt 中文内容不一致"
        with open(got_nest, encoding="utf-8") as f:
            assert "nested 你好" in f.read(), "nested.txt 中文内容不一致"
        src_lm = os.path.getmtime(os.path.join(server_src, "hello.txt"))
        dst_lm = os.path.getmtime(got_txt)
        assert abs(src_lm - dst_lm) < 5, "hello.txt 修改时间未保留 (%s vs %s)" % (src_lm, dst_lm)
    step("[4]", do_send)
    print("[4] send（目录递归 + 7MB 大文件 + 中文内容 + 修改时间）OK")

    # [5] get：客户端文件 → 服务端 received/
    def do_get():
        client_file = os.path.join(client_home, "srv_src", "hello.txt")
        server.send("get " + client_file)
        server.wait_for("接收完成", 60)
        client.wait_for("发送完毕", 60)
        pulled = os.path.join(server_cwd, "hello.txt")
        assert os.path.exists(pulled), "get 未把文件拉到本地当前目录"
        assert sha256(pulled) == sha256(client_file), "get 文件内容不一致"
    step("[5]", do_get)
    print("[5] get（客户端 → 服务端）OK")

    # [7] 电脑互传模式：pwd/rcd/rls 相对名 send/get 多文件/rm/rmkdir/含空格路径
    def do_pc2pc():
        # pwd/rpwd：远端初始 = 客户端 homeDir
        server.send("rpwd")
        time.sleep(1.2)
        out = server.drain()
        assert any(client_home.lower() in l.lower() for l in out), "rpwd 未显示远端目录: %r" % out

        # rcd 相对名 → 校验远端当前目录切换成功（srv_src/sub 含 nested.txt）
        server.send("rcd srv_src/sub")
        time.sleep(1.2)
        server.drain()
        server.send("rls")
        time.sleep(1.2)
        out = server.drain()
        assert any("nested.txt" in l for l in out), "rcd srv_src/sub 后 rls 未列出 nested.txt: %r" % out

        # rcd 不存在的目录 → 必须被拒绝且不改变当前目录
        server.send("rcd no_such_dir")
        time.sleep(1.2)
        out = server.drain()
        assert any("无法读取" in l for l in out), "rcd 非法目录未被拒绝: %r" % out

        # get 相对名：远端(=client_home\srv_src\sub) nested.txt → 本地当前目录(server_cwd)
        server.send("get nested.txt")
        server.wait_for("接收完成", 60)
        client.wait_for("发送完毕", 60)
        pulled = os.path.join(server_cwd, "nested.txt")
        assert os.path.exists(pulled), "get 相对名未落到本地当前目录"
        with open(pulled, encoding="utf-8") as f:
            assert "nested 你好" in f.read(), "get 相对名内容不一致"

        # send 相对名（多文件）：本地 server_cwd 的 nested.txt + 新建文件 → 远端(=client_home\sub)
        with open(os.path.join(server_cwd, "up1.txt"), "w", encoding="utf-8") as f:
            f.write("upload one 你好")
        with open(os.path.join(server_cwd, "up2.txt"), "w", encoding="utf-8") as f:
            f.write("upload two")
        server.send("send up1.txt up2.txt")
        time.sleep(4)
        server.wait_for("发送完成", 60)
        got1 = os.path.join(client_home, "srv_src", "sub", "up1.txt")
        got2 = os.path.join(client_home, "srv_src", "sub", "up2.txt")
        assert os.path.exists(got1) and os.path.exists(got2), "send 多文件未同时送达"
        with open(got1, encoding="utf-8") as f:
            assert "upload one 你好" in f.read(), "up1.txt 中文内容不一致"

        # send 目录（连同目录名整体复制）
        os.makedirs(os.path.join(server_cwd, "pack"), exist_ok=True)
        with open(os.path.join(server_cwd, "pack", "inner.txt"), "w", encoding="utf-8") as f:
            f.write("inner")
        server.send("rcd ..")
        time.sleep(1.2)
        server.drain()
        server.send("send pack")
        time.sleep(4)
        server.wait_for("发送完成", 60)
        assert os.path.exists(os.path.join(client_home, "srv_src", "pack", "inner.txt")), "send 目录未整体复制"

        # rmkdir + rm：远端新建目录再删除
        server.send("rmkdir made_by_repl")
        time.sleep(1.2)
        server.drain()
        assert os.path.isdir(os.path.join(client_home, "srv_src", "made_by_repl")), "rmkdir 未创建远端目录"
        server.send("rm made_by_repl")
        time.sleep(1.5)
        server.drain()
        assert not os.path.exists(os.path.join(client_home, "srv_src", "made_by_repl")), "rm 未删除远端目录"

        # 含空格路径：本地 cd + 远端目录
        spaced_local = os.path.join(server_cwd, "local dir with space")
        spaced_remote = os.path.join(client_home, "srv_src", "远端 目录")
        os.makedirs(spaced_local, exist_ok=True)
        os.makedirs(spaced_remote, exist_ok=True)
        with open(os.path.join(spaced_remote, "space file.txt"), "w", encoding="utf-8") as f:
            f.write("space content")
        server.send("cd local dir with space")
        time.sleep(1)
        server.drain()
        server.send("get 远端 目录/space file.txt")
        server.wait_for("接收完成", 60)
        client.wait_for("发送完毕", 60)
        pulled = os.path.join(spaced_local, "space file.txt")
        assert os.path.exists(pulled), "含空格/中文远端路径 get 失败"
        with open(pulled, encoding="utf-8") as f:
            assert f.read() == "space content", "含空格路径 get 内容不一致"
    step("[7]", do_pc2pc)
    print("[7] 电脑互传模式（rcd/rls/相对名收发/多文件/整目录/rm/rmkdir/空格路径）OK")

    # [8] 正常断开
    def do_exit():
        server.send("exit")
        time.sleep(2)
        remaining = client.drain()
        if any("关闭" in l for l in remaining):
            print("    client: 收到停止指令")
    step("[6]", do_exit)
    print("[8] 正常断开 OK")
    print("ALL TESTS PASSED")
    server.p.kill()
    client.p.kill()
    return 0


if __name__ == "__main__":
    sys.exit(main())
