using System;

namespace Notes
{
    public class Notebook : Base
    {
        private readonly List<string> items = new List<string>();

        public Notebook(string name)
        {
            Name = name;
        }

        public string Name { get; set; }

        public async Task<int> RunAsync(int limit)
        {
            if (items.Count == 0)
            {
                return 0;
            }
            foreach (var item in items)
            {
                Console.WriteLine(item);
            }
            return items.Count;
        }

        internal static void Helper()
        {
            while (true)
            {
                break;
            }
        }
    }

    interface IListener
    {
        void Changed(string what);
    }

    struct Point
    {
        public int X;
    }

    enum Kind { A, B }
}
