// 与 Java 版 top.weixiansen574.nio.DataByteChannel 等价：
// 大端序 + writeUTF（ushort 长度 + UTF-8 字节），协议两端必须逐字节一致。
// 所有网络错误统一转成 IOException 抛出，上层只按 IOException 处理断线。
using System;
using System.IO;
using System.Net.Sockets;
using System.Text;

namespace HybridFileXferCs
{
    class DataByteChannel
    {
        public const int MAX_UTF_BYTES = 65535;

        private readonly Stream stream;
        private readonly byte[] scratch = new byte[8];

        public DataByteChannel(Stream stream) { this.stream = stream; }

        public DataByteChannel(Socket socket) : this(new NetworkStream(socket, true)) { }

        public void Close()
        {
            try { stream.Close(); } catch (IOException) { } catch (SocketException) { }
        }

        private int RawRead(byte[] b, int off, int len)
        {
            try { return stream.Read(b, off, len); }
            catch (SocketException e) { throw new IOException("socket error: " + e.Message, e); }
            catch (ObjectDisposedException e) { throw new IOException("socket closed", e); }
        }

        private void RawWrite(byte[] b, int off, int len)
        {
            try { stream.Write(b, off, len); }
            catch (SocketException e) { throw new IOException("socket error: " + e.Message, e); }
            catch (ObjectDisposedException e) { throw new IOException("socket closed", e); }
        }

        public void ReadFully(byte[] b, int off, int len)
        {
            int got = 0;
            while (got < len)
            {
                int n = RawRead(b, off + got, len - got);
                if (n <= 0) throw new EndOfStreamException();
                got += n;
            }
        }

        public void ReadFully(byte[] b) { ReadFully(b, 0, b.Length); }

        public bool ReadBoolean() { return ReadByte() != 0; }

        public byte ReadByte()
        {
            ReadFully(scratch, 0, 1);
            return scratch[0];
        }

        public int ReadUnsignedShort()
        {
            ReadFully(scratch, 0, 2);
            return (scratch[0] << 8) | scratch[1];
        }

        public short ReadShort() { return (short)ReadUnsignedShort(); }

        public int ReadInt()
        {
            ReadFully(scratch, 0, 4);
            return (scratch[0] << 24) | (scratch[1] << 16) | (scratch[2] << 8) | scratch[3];
        }

        public long ReadLong()
        {
            ReadFully(scratch, 0, 8);
            long v = 0;
            for (int i = 0; i < 8; i++) v = (v << 8) | (scratch[i] & 0xFFL);
            return v;
        }

        public string ReadUTF()
        {
            int len = ReadUnsignedShort();
            byte[] bytes = new byte[len];
            ReadFully(bytes, 0, len);
            return Encoding.UTF8.GetString(bytes);
        }

        public void Write(byte[] b) { RawWrite(b, 0, b.Length); }

        public void Write(byte[] b, int off, int len) { RawWrite(b, off, len); }

        public void WriteBoolean(bool v) { WriteByte(v ? (byte)1 : (byte)0); }

        public void WriteByte(byte v)
        {
            scratch[0] = v;
            RawWrite(scratch, 0, 1);
        }

        public void WriteShort(int v)
        {
            scratch[0] = (byte)((v >> 8) & 0xFF);
            scratch[1] = (byte)(v & 0xFF);
            RawWrite(scratch, 0, 2);
        }

        public void WriteInt(int v)
        {
            scratch[0] = (byte)((v >> 24) & 0xFF);
            scratch[1] = (byte)((v >> 16) & 0xFF);
            scratch[2] = (byte)((v >> 8) & 0xFF);
            scratch[3] = (byte)(v & 0xFF);
            RawWrite(scratch, 0, 4);
        }

        public void WriteLong(long v)
        {
            for (int i = 0; i < 8; i++) scratch[i] = (byte)((v >> (56 - i * 8)) & 0xFF);
            RawWrite(scratch, 0, 8);
        }

        public void WriteUTF(string s)
        {
            byte[] bytes = Encoding.UTF8.GetBytes(s);
            if (bytes.Length > MAX_UTF_BYTES)
                throw new IOException("String too long: " + bytes.Length + " bytes");
            WriteShort(bytes.Length);
            RawWrite(bytes, 0, bytes.Length);
        }
    }
}
