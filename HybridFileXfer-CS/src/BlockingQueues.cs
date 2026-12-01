// 阻塞队列原语（等价于 Java LinkedBlockingDeque 的子集：尾部入队 + 头部插队 + 阻塞取出）。
using System;
using System.Collections.Generic;
using System.Threading;

namespace HybridFileXferCs
{
    class BlockingDeque<T>
    {
        private readonly object sync = new object();
        private readonly LinkedList<T> list = new LinkedList<T>();
        private bool closed = false;

        public void Add(T item)
        {
            lock (sync)
            {
                list.AddLast(item);
                Monitor.PulseAll(sync);
            }
        }

        public void AddFirst(T item)
        {
            lock (sync)
            {
                list.AddFirst(item);
                Monitor.PulseAll(sync);
            }
        }

        /** 阻塞取出；队列已关闭且为空时抛出 ThreadInterruptedException */
        public T Take()
        {
            lock (sync)
            {
                while (list.Count == 0)
                {
                    if (closed) throw new ThreadInterruptedException("deque closed");
                    Monitor.Wait(sync);
                }
                T item = list.First.Value;
                list.RemoveFirst();
                return item;
            }
        }

        /** 关闭队列：清空并唤醒所有等待者（等价于 Java 中断取块线程的效果） */
        public void Close()
        {
            lock (sync)
            {
                closed = true;
                list.Clear();
                Monitor.PulseAll(sync);
            }
        }

        /** 回收队列中残留元素（仅用于关闭前的资源回收） */
        public List<T> Drain()
        {
            lock (sync)
            {
                List<T> remain = new List<T>(list);
                list.Clear();
                return remain;
            }
        }
    }

    /** 1MB 缓冲区块池（等价于 Java LinkedBlockingDeque<ByteBuffer>） */
    class BufferPool
    {
        private readonly object sync = new object();
        private readonly Queue<byte[]> pool = new Queue<byte[]>();

        public void Add(byte[] buffer)
        {
            lock (sync)
            {
                pool.Enqueue(buffer);
                Monitor.PulseAll(sync);
            }
        }

        public byte[] Take()
        {
            lock (sync)
            {
                while (pool.Count == 0) Monitor.Wait(sync);
                return pool.Dequeue();
            }
        }

        public void Clear()
        {
            lock (sync) pool.Clear();
        }
    }
}
