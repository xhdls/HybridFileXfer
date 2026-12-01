// 数据 Bean：TrafficInfo / RemoteFile / ServerNetInterface / DiscoveredServer
using System;
using System.Collections.Generic;
using System.IO;
using System.Net;

namespace HybridFileXferCs
{
    class TrafficInfo
    {
        public string IName;
        public long UploadTraffic;
        public long DownloadTraffic;

        public TrafficInfo() { }
        public TrafficInfo(string iName) { IName = iName; }
        public TrafficInfo(string iName, long upload, long download)
        {
            IName = iName; UploadTraffic = upload; DownloadTraffic = download;
        }
    }

    class RemoteFile
    {
        public string Name { get; private set; }
        public string Path { get; private set; }
        public long LastModified { get; private set; }
        public long Size { get; private set; }
        public bool IsDirectory { get; private set; }

        private static long LastWriteUtcMs(string path)
        {
            try
            {
                if (!Directory.Exists(path) && !File.Exists(path)) return 0;
                return ((DateTimeOffset)File.GetLastWriteTimeUtc(path)).ToUnixTimeMilliseconds();
            }
            catch (Exception) { return 0; }
        }

        /** 等价于 Java new RemoteFile(File) */
        public RemoteFile(string path)
        {
            Path = path;
            IsDirectory = Directory.Exists(path);
            Name = System.IO.Path.GetFileName(path);
            if (Name == null) Name = "";
            LastModified = LastWriteUtcMs(path);
            Size = (!IsDirectory && File.Exists(path)) ? new FileInfo(path).Length : 0;
        }

        /** 等价于 Java new RemoteFile(name, path, lastModified, size, isDirectory) */
        public RemoteFile(string name, string path, long lastModified, long size, bool isDirectory)
        {
            Name = name; Path = path; LastModified = lastModified;
            Size = size; IsDirectory = isDirectory;
        }

        public RemoteFile(RemoteFile file)
        {
            Name = file.Name; Path = file.Path; LastModified = file.LastModified;
            Size = file.Size; IsDirectory = file.IsDirectory;
        }

        public override string ToString()
        {
            return "RemoteFile{path=" + Path + ", isDirectory=" + IsDirectory + "}";
        }
    }

    class ServerNetInterface
    {
        public readonly string Name;
        public readonly IPAddress Address;
        public readonly IPAddress ClientBindAddress;

        public ServerNetInterface(string name, IPAddress address, IPAddress clientBindAddress)
        {
            Name = name; Address = address; ClientBindAddress = clientBindAddress;
        }

        public override string ToString()
        {
            return "ServerNetInterface{name=" + Name + ", address=" + Address + "}";
        }
    }

    class DiscoveredServer
    {
        public readonly string Name;
        public readonly string Platform;
        public readonly List<string> Ips;
        public readonly int Port;

        public DiscoveredServer(string name, string platform, List<string> ips, int port)
        {
            Name = name; Platform = platform; Ips = ips; Port = port;
        }

        public override string ToString()
        {
            return Name + " [" + Platform + "] " + string.Join(", ", Ips.ToArray()) + ":" + Port;
        }
    }
}
