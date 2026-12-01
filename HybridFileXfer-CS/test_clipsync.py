# -*- coding: utf-8 -*-
"""剪贴板同步端到端自测（补 test_e2e.py 的空白）。

test_e2e.py 只覆盖 PC↔PC 的快传，剪贴板同步（5940 / CLIP_* 协议）完全没有用例，
2026-09-14 代码审查发现的 P1（旧会话抹掉新会话状态 → 电脑→手机静默失效）
和 P2（重复开关累积轮询线程）都藏在这片盲区里。

本脚本扮演"假手机"：
  1. 在 5740 上做 HFX 服务端握手（与 C# 客户端对连），然后发 CLIP_SYNC_NOTIFY 驱动电脑端；
  2. 在 5940 上做剪贴板服务端握手（CLIPSYNC_CLIENT + 版本 2）；
  3. 校验两个方向：电脑→手机（靠设置 Windows 剪贴板触发）、手机→电脑（靠回读剪贴板校验）；
  4. 关键回归：连续「关闭→开启」一次后，电脑→手机方向必须仍然可用（P1/P2 的回归用例）。

用法：python test_clipsync.py
"""
import ctypes
import os
import socket
import struct
import subprocess
import sys
import threading
import time

ROOT = os.path.dirname(os.path.abspath(__file__))
EXE = os.path.join(ROOT, "HybridFileXfer.exe")
WORK = os.path.join(ROOT, "testrun_clip")

HFX_PORT = 5740
CLIP_PORT = 5940
VERSION_CODE = 302
BUFFER_COUNT = 16

CTL_CLIP_SYNC_NOTIFY = 20
CLIP_TEXT = 0
CLIP_IMAGE = 1
CLIP_PING = 2


# ----------------------------- Windows 剪贴板 -----------------------------
user32 = ctypes.windll.user32
kernel32 = ctypes.windll.kernel32
CF_UNICODETEXT = 13
GMEM_MOVEABLE = 0x0002

# 必须声明 restype/argtypes：句柄是 64 位，ctypes 默认按 c_int(32 位) 返回会被截断成 0
kernel32.GlobalAlloc.restype = ctypes.c_void_p
kernel32.GlobalAlloc.argtypes = [ctypes.c_uint, ctypes.c_size_t]
kernel32.GlobalLock.restype = ctypes.c_void_p
kernel32.GlobalLock.argtypes = [ctypes.c_void_p]
kernel32.GlobalUnlock.restype = ctypes.c_int
kernel32.GlobalUnlock.argtypes = [ctypes.c_void_p]
user32.OpenClipboard.restype = ctypes.c_int
user32.OpenClipboard.argtypes = [ctypes.c_void_p]
user32.EmptyClipboard.restype = ctypes.c_int
user32.CloseClipboard.restype = ctypes.c_int
user32.SetClipboardData.restype = ctypes.c_void_p
user32.SetClipboardData.argtypes = [ctypes.c_uint, ctypes.c_void_p]
user32.GetClipboardData.restype = ctypes.c_void_p
user32.GetClipboardData.argtypes = [ctypes.c_uint]


def set_clipboard_text(text):
    for _ in range(20):
        if user32.OpenClipboard(None):
            break
        time.sleep(0.05)
    else:
        raise RuntimeError("OpenClipboard 失败（剪贴板被占用）")
    try:
        user32.EmptyClipboard()
        data = text.encode("utf-16-le") + b"\x00\x00"
        h = kernel32.GlobalAlloc(GMEM_MOVEABLE, len(data))
        ptr = kernel32.GlobalLock(h)
        ctypes.memmove(ptr, data, len(data))
        kernel32.GlobalUnlock(h)
        if not user32.SetClipboardData(CF_UNICODETEXT, h):
            raise RuntimeError("SetClipboardData 失败")
    finally:
        user32.CloseClipboard()


def get_clipboard_text():
    for _ in range(20):
        if user32.OpenClipboard(None):
            break
        time.sleep(0.05)
    else:
        return None
    try:
        h = user32.GetClipboardData(CF_UNICODETEXT)
        if not h:
            return None
        ptr = kernel32.GlobalLock(h)
        if not ptr:
            return None
        try:
            return ctypes.wstring_at(ptr)
        finally:
            kernel32.GlobalUnlock(h)
    finally:
        user32.CloseClipboard()


# ----------------------------- 协议读写 -----------------------------
def recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return buf


def recv_short(sock):
    b = recv_exact(sock, 2)
    return None if b is None else struct.unpack(">h", b)[0]


def recv_int(sock):
    b = recv_exact(sock, 4)
    return None if b is None else struct.unpack(">i", b)[0]


def recv_bool(sock):
    b = recv_exact(sock, 1)
    return None if b is None else b[0] != 0


def recv_utf(sock):
    n = struct.unpack(">H", recv_exact(sock, 2))[0]
    b = recv_exact(sock, n)
    return None if b is None else b.decode("utf-8")


def w_bool(sock, v):
    sock.sendall(b"\x01" if v else b"\x00")


def w_int(sock, v):
    sock.sendall(struct.pack(">i", v))


def w_short(sock, v):
    sock.sendall(struct.pack(">h", v))


def w_utf(sock, s):
    b = s.encode("utf-8")
    sock.sendall(struct.pack(">H", len(b)) + b)


# ----------------------------- 进程线程数 -----------------------------
# 用于检测「重复开关是否残留剪贴板轮询线程」（P2 的硬指标）。
from ctypes import wintypes

TH32CS_SNAPTHREAD = 0x00000004
INVALID_HANDLE_VALUE = ctypes.c_void_p(-1).value


class THREADENTRY32(ctypes.Structure):
    _fields_ = [("dwSize", wintypes.DWORD),
                ("cntUsage", wintypes.DWORD),
                ("th32ThreadID", wintypes.DWORD),
                ("th32OwnerProcessID", wintypes.DWORD),
                ("tpBasePri", ctypes.c_long),
                ("tpDeltaPri", ctypes.c_long),
                ("dwFlags", wintypes.DWORD)]


def count_threads(pid):
    k = ctypes.windll.kernel32
    k.CreateToolhelp32Snapshot.restype = ctypes.c_void_p
    k.CreateToolhelp32Snapshot.argtypes = [wintypes.DWORD, wintypes.DWORD]
    k.Thread32First.argtypes = [ctypes.c_void_p, ctypes.POINTER(THREADENTRY32)]
    k.Thread32Next.argtypes = [ctypes.c_void_p, ctypes.POINTER(THREADENTRY32)]
    k.CloseHandle.argtypes = [ctypes.c_void_p]

    snap = k.CreateToolhelp32Snapshot(TH32CS_SNAPTHREAD, 0)
    if not snap or snap == INVALID_HANDLE_VALUE:
        return -1
    n = 0
    te = THREADENTRY32()
    te.dwSize = ctypes.sizeof(THREADENTRY32)
    try:
        ok = k.Thread32First(ctypes.c_void_p(snap), ctypes.byref(te))
        while ok:
            if te.th32OwnerProcessID == pid:
                n += 1
            ok = k.Thread32Next(ctypes.c_void_p(snap), ctypes.byref(te))
    finally:
        k.CloseHandle(ctypes.c_void_p(snap))
    return n


# ----------------------------- 假手机 -----------------------------
class FakePhone(object):
    def __init__(self):
        self.errors = []
        self.hfx_lsn = None
        self.clip_lsn = None
        self.ctl = None          # HFX 控制通道
        self.transfer = []       # HFX 传输通道
        self.clip_conns = []     # 每次剪贴板会话的连接
        self._stop = False

    # ---- 监听 ----
    def start(self):
        self.hfx_lsn = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.hfx_lsn.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.hfx_lsn.bind(("127.0.0.1", HFX_PORT))
        self.hfx_lsn.listen(16)
        self.clip_lsn = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.clip_lsn.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.clip_lsn.bind(("127.0.0.1", CLIP_PORT))
        self.clip_lsn.listen(4)
        threading.Thread(target=self._hfx_server, daemon=True).start()
        threading.Thread(target=self._clip_server, daemon=True).start()

    def stop(self):
        self._stop = True
        for s in [self.hfx_lsn, self.clip_lsn, self.ctl] + self.transfer + self.clip_conns:
            try:
                if s:
                    s.close()
            except Exception:
                pass

    # ---- HFX 服务端握手（对应 C# HfxClient.Connect 的读取顺序） ----
    def _hfx_server(self):
        try:
            conn, _ = self.hfx_lsn.accept()
            conn.settimeout(30)
            self.ctl = conn
            header = recv_exact(conn, 4)
            if header != b"HFXC":
                self.errors.append("控制通道头不对: %r" % header)
                return
            ver = recv_int(conn)
            if ver != VERSION_CODE:
                self.errors.append("版本号不对: %s" % ver)
                return
            w_bool(conn, True)                       # 版本匹配
            w_int(conn, 1)                           # 网卡数量
            w_utf(conn, "fake0")                     # 网卡名
            conn.sendall(bytes([4]) + bytes([127, 0, 0, 1]))  # 地址
            conn.sendall(bytes([0]))                 # 无绑定地址

            # 传输通道协商：客户端先报结果，成功则服务端 accept 并回 true
            ok = recv_bool(conn)
            name = recv_utf(conn)
            if not ok:
                self.errors.append("客户端报告传输通道失败")
                return
            tconn, _ = self.hfx_lsn.accept()
            tconn.settimeout(30)
            self.transfer.append(tconn)
            w_bool(conn, True)

            w_int(conn, BUFFER_COUNT)                # 客户端该分配的缓冲区块数
            if not recv_bool(conn):
                self.errors.append("客户端拒绝分配缓冲")
                return
            w_bool(conn, True)                       # 我这边也没问题
            recv_int(conn)                           # 客户端的文件系统
            recv_utf(conn)                           # 客户端的 homeDir
            print("    [HFX] 握手完成，通道=%s" % name)
        except Exception as e:
            if not self._stop:
                self.errors.append("HFX 服务端异常: %r" % (e,))

    # ---- 剪贴板服务端（可以接受多次连接，对应多次开关） ----
    def _clip_server(self):
        while not self._stop:
            try:
                conn, _ = self.clip_lsn.accept()
            except Exception:
                return
            try:
                conn.settimeout(30)
                header = recv_exact(conn, len(b"CLIPSYNC_CLIENT"))
                if header != b"CLIPSYNC_CLIENT":
                    self.errors.append("剪贴板头不对: %r" % header)
                    conn.close()
                    continue
                ver = recv_int(conn)
                if ver != 2:
                    self.errors.append("剪贴板协议版本不对: %s" % ver)
                    conn.close()
                    continue
                w_bool(conn, True)
                w_utf(conn, "假手机")
                self.clip_conns.append(conn)
                print("    [CLIP] 剪贴板通道已建立（第 %d 条）" % len(self.clip_conns))
            except Exception as e:
                if not self._stop:
                    self.errors.append("剪贴板服务端异常: %r" % (e,))

    # ---- 驱动电脑端开启/关闭剪贴板同步 ----
    def notify(self, enabled):
        w_short(self.ctl, CTL_CLIP_SYNC_NOTIFY)
        w_bool(self.ctl, enabled)

    def wait_clip_conn(self, index, timeout=8):
        end = time.time() + timeout
        while time.time() < end:
            if len(self.clip_conns) > index:
                return self.clip_conns[index]
            time.sleep(0.05)
        return None

    # ---- 收一条「内容包含 expect」的 CLIP_TEXT（忽略 PING / 其它文本 / 图片） ----
    def wait_text_matching(self, conn, expect, timeout=8):
        """返回 (text, seen_list)。seen_list 记录期间收到的所有内容，便于失败时看清发生了什么。"""
        conn.settimeout(timeout)
        deadline = time.time() + timeout
        seen = []
        while time.time() < deadline:
            try:
                cmd = recv_short(conn)
            except socket.timeout:
                break
            except Exception:
                break
            if cmd is None:
                break
            if cmd == CLIP_PING:
                continue
            if cmd == CLIP_TEXT:
                recv_utf(conn)                  # origin
                text = recv_utf(conn)
                seen.append(text)
                if expect in text:
                    return text, seen
            elif cmd == CLIP_IMAGE:
                recv_utf(conn)
                recv_utf(conn)
                n = recv_int(conn)
                recv_exact(conn, n)
                seen.append("<image %d bytes>" % n)
        return None, seen

    def send_text(self, conn, text, origin="fake-phone"):
        w_short(conn, CLIP_TEXT)
        w_utf(conn, origin)
        w_utf(conn, text)

    # ---- 判断某条连接是否已被对端关闭 ----
    def is_closed(self, conn, timeout=3):
        conn.settimeout(timeout)
        try:
            data = conn.recv(1, socket.MSG_PEEK)
            return data == b""
        except socket.timeout:
            return False
        except Exception:
            return True


# ----------------------------- 主流程 -----------------------------
def main():
    os.makedirs(WORK, exist_ok=True)
    phone = FakePhone()
    phone.start()

    proc = subprocess.Popen(
        [EXE, "-c", "127.0.0.1", "-d", WORK],
        cwd=WORK, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT, bufsize=0)

    out_lines = []

    def reader():
        while True:
            b = proc.stdout.readline()
            if not b:
                return
            line = b.decode("utf-8", "replace").rstrip("\r\n")
            out_lines.append(line)
            print("      | " + line)

    threading.Thread(target=reader, daemon=True).start()

    failures = []

    def check(name, cond, extra=""):
        print("  [%s] %s %s" % ("OK" if cond else "FAIL", name, extra))
        if not cond:
            failures.append(name)

    try:
        # --- 1) 等 HFX 握手完成 ---
        end = time.time() + 15
        while time.time() < end and phone.ctl is None:
            time.sleep(0.05)
        check("1 假手机与电脑端建立 HFX 控制通道", phone.ctl is not None)
        if phone.ctl is None:
            return finish(phone, proc, out_lines, failures)

        # --- 2) 通知开启剪贴板同步，等剪贴板通道 ---
        set_clipboard_text("baseline-%d" % int(time.time()))
        time.sleep(0.5)
        phone.notify(True)
        c1 = phone.wait_clip_conn(0)
        check("2 电脑端主动连上 5940 建立剪贴板通道", c1 is not None)
        if c1 is None:
            return finish(phone, proc, out_lines, failures)
        time.sleep(1.5)
        base_threads = count_threads(proc.pid)
        print("      (第 1 个会话稳定后，电脑端线程数 %d)" % base_threads)

        # --- 3) 电脑 → 手机（P1 的方向）---
        token1 = "pc2phone-%d" % int(time.time())
        set_clipboard_text(token1)
        text1, seen1 = phone.wait_text_matching(c1, token1)
        check("3 电脑剪贴板变化能推送到手机", text1 == token1,
              "" if text1 == token1 else "(期间收到 %r)" % (seen1,))

        # --- 4) 手机 → 电脑 ---
        token2 = "phone2pc-%d" % int(time.time())
        phone.send_text(c1, token2)
        ok = False
        end = time.time() + 6
        while time.time() < end:
            if get_clipboard_text() == token2:
                ok = True
                break
            time.sleep(0.1)
        check("4 手机推送的文本能写进电脑剪贴板", ok,
              "" if ok else "(实际剪贴板=%r)" % (get_clipboard_text(),))

        # --- 5) 关键回归：关闭→开启 之后，电脑→手机 必须仍然可用（P1）---
        phone.notify(False)
        time.sleep(0.3)
        phone.notify(True)
        c2 = phone.wait_clip_conn(1)
        check("5 重新开启后建立新的剪贴板通道", c2 is not None)
        if c2 is None:
            return finish(phone, proc, out_lines, failures)

        token3 = "after-toggle-%d" % int(time.time())
        set_clipboard_text(token3)
        text3, seen3 = phone.wait_text_matching(c2, token3)
        check("6 【P1 回归】开关一次后 电脑→手机 仍然可用", text3 == token3,
              "" if text3 == token3 else "(期间收到 %r)" % (seen3,))

        # --- 7) 旧连接应已断开，且没有多余的新连接 ---
        time.sleep(0.6)
        check("7 旧剪贴板连接已被关闭", phone.is_closed(c1))
        check("8 没有多余的会话连接（应恰好 2 条）", len(phone.clip_conns) == 2,
              "(实际 %d 条)" % len(phone.clip_conns))

        # --- 8) 再开关一次，确认可重复 ---
        phone.notify(False)
        time.sleep(0.2)
        phone.notify(True)
        c3 = phone.wait_clip_conn(2)
        check("9 第二次开关仍能建立通道", c3 is not None)
        if c3 is not None:
            token4 = "toggle2-%d" % int(time.time())
            set_clipboard_text(token4)
            text4, seen4 = phone.wait_text_matching(c3, token4)
            check("10 第二次开关后 电脑→手机 仍然可用", text4 == token4,
                  "" if text4 == token4 else "(期间收到 %r)" % (seen4,))
        time.sleep(0.6)
        check("11 累计会话数应为 3（无额外残留）", len(phone.clip_conns) == 3,
              "(实际 %d 条)" % len(phone.clip_conns))

        # --- 12) P2 硬指标：再快速开关两次，看线程数会不会被残留 ---
        # 旧实现每个旧 worker 退出条件依赖全局静态标志，重复开关会一个接一个地残留下来，
        # 5 个会话应该稳定在"1 个会话线程 + 1 个剪贴板线程"，而不是随开关次数线性增长。
        for _ in range(2):
            phone.notify(False)
            time.sleep(0.15)
            phone.notify(True)
            phone.wait_clip_conn(len(phone.clip_conns), timeout=6)
        time.sleep(2.0)
        after_threads = count_threads(proc.pid)
        check("12 【P2 回归】多次开关后线程数未持续增长",
              base_threads > 0 and after_threads > 0 and (after_threads - base_threads) <= 1,
              "(第 1 个会话 %d → 第 5 个会话 %d，差 %+d)" % (base_threads, after_threads,
                                                          after_threads - base_threads))

        # --- 13) 一次剪贴板变化只应推送一次（有 worker 残留时会重复推）---
        token5 = "single-push-%d" % int(time.time())
        mark = len(out_lines)
        set_clipboard_text(token5)
        time.sleep(2.5)
        pushes = [l for l in out_lines[mark:] if "已同步文本到手机" in l and token5 in l]
        check("13 一次剪贴板变化只推送一次", len(pushes) == 1,
              "(实际 %d 次)" % len(pushes))

    finally:
        finish(phone, proc, out_lines, failures)

    print()
    if failures:
        print("FAILED: " + ", ".join(failures))
        return 1
    print("ALL CLIPSYNC TESTS PASSED")
    return 0


def finish(phone, proc, out_lines, failures):
    phone.stop()
    try:
        proc.kill()
    except Exception:
        pass
    print()
    if phone.errors:
        print("假手机记录到的错误：")
        for e in phone.errors:
            print("   ! " + e)
        failures.append("假手机内部错误")
    # 汇总电脑端输出里有没有"未处理异常"
    for l in out_lines:
        if "未处理异常" in l or "Unhandled" in l:
            failures.append("电脑端出现未处理异常")
            print("！电脑端出现未处理异常：%s" % l)
    return 0 if not failures else 1


if __name__ == "__main__":
    sys.exit(main())
