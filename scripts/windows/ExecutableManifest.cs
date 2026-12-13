using System;
using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;

namespace ArchiveCompressPackaging
{
    public static class ExecutableManifest
    {
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern IntPtr BeginUpdateResource(string path, bool deleteExistingResources);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern bool UpdateResource(IntPtr update, IntPtr type, IntPtr id, ushort language, byte[] data, uint length);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern bool EndUpdateResource(IntPtr update, bool discard);

        public static void Apply(string executable, string manifest, ushort language)
        {
            byte[] data = File.ReadAllBytes(manifest);
            IntPtr update = BeginUpdateResource(executable, false);
            if (update == IntPtr.Zero)
                throw new Win32Exception();

            if (!UpdateResource(update, new IntPtr(24), new IntPtr(1), language, data, (uint)data.Length))
            {
                int error = Marshal.GetLastWin32Error();
                EndUpdateResource(update, true);
                throw new Win32Exception(error);
            }

            if (!EndUpdateResource(update, false))
                throw new Win32Exception();
        }
    }
}
