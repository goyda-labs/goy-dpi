using System;
using System.Linq;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;

namespace ZapretWidget
{
    internal static class WarpQuic
    {
        private static readonly byte[] InitialSalt =
        {
            0x38, 0x76, 0x2c, 0xf7, 0xf5, 0x59, 0x34, 0xb3, 0x4d, 0x17,
            0x9a, 0xe6, 0xa4, 0xc8, 0x0c, 0xad, 0xcc, 0xbb, 0x7f, 0x0a
        };
        private static readonly string[] ServerNames =
        {
            "cdnjs.cloudflare.com", "cloudflare.com", "speed.cloudflare.com",
            "wikipedia.org", "pypi.org", "microsoft.com"
        };

        internal static string CreateI1()
        {
            var random = new byte[32];
            var selection = new byte[2];
            using (var rng = RandomNumberGenerator.Create())
            {
                rng.GetBytes(random);
                rng.GetBytes(selection);
            }
            var packet = CreatePacket(ServerNames[selection[1] % ServerNames.Length], selection[0], random);
            return "I1 = <b 0x" + BitConverter.ToString(packet).Replace("-", "").ToLowerInvariant() + ">";
        }

        // The project's variant 2 uses two CRYPTO frames from an SNI-only ClientHello.
        internal static byte[] CreatePacket(string serverName, byte destinationId, byte[] random)
        {
            byte[] name = Encoding.ASCII.GetBytes(serverName);
            byte[] sni = Length16(Join(new byte[] { 0 }, Length16(name)));
            byte[] extensions = Length16(Join(new byte[] { 0, 0 }, Length16(sni)));
            byte[] hello = Join(new byte[] { 3, 3 }, random, new byte[4], extensions);
            byte[] frameTail = hello.Skip(34).ToArray();
            byte[] payload = Join(new byte[] { 6, 0, 1, 1, 6, 38 }, VarInt(frameTail.Length), frameTail);

            byte[] header = Join(new byte[] { 0xc0, 0, 0, 0, 1, 1, destinationId, 0, 0 },
                VarInt(1 + payload.Length + 16), new byte[] { 0 });
            byte[] secret = Derive(Hmac(InitialSalt, new[] { destinationId }), "client in", 32);
            byte[] encrypted = Encrypt(Derive(secret, "quic key", 16), Derive(secret, "quic iv", 12), header, payload);
            using (var aes = Aes.Create())
            {
                aes.Mode = CipherMode.ECB;
                aes.Padding = PaddingMode.None;
                aes.Key = Derive(secret, "quic hp", 16);
                using (var transform = aes.CreateEncryptor())
                {
                    byte[] mask = transform.TransformFinalBlock(encrypted, 3, 16);
                    header[0] ^= (byte)(mask[0] & 0x0f);
                    header[header.Length - 1] ^= mask[1];
                }
            }
            return Join(header, encrypted);
        }

        private static byte[] Derive(byte[] key, string label, int size)
        {
            byte[] name = Encoding.ASCII.GetBytes("tls13 " + label);
            return Hmac(key, Join(new byte[] { 0, (byte)size, (byte)name.Length }, name, new byte[] { 0, 1 }))
                .Take(size).ToArray();
        }

        private static byte[] Hmac(byte[] key, byte[] bytes)
        {
            using (var hmac = new HMACSHA256(key)) return hmac.ComputeHash(bytes);
        }

        private static byte[] Join(params byte[][] parts)
        {
            return parts.SelectMany(part => part).ToArray();
        }

        private static byte[] Length16(byte[] bytes)
        {
            return Join(new[] { (byte)(bytes.Length >> 8), (byte)bytes.Length }, bytes);
        }

        private static byte[] VarInt(int value)
        {
            if (value < 64) return new[] { (byte)value };
            return new[] { (byte)(0x40 | (value >> 8)), (byte)value };
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct AuthInfo
        {
            public int Size, Version;
            public IntPtr Nonce;
            public int NonceLength;
            public IntPtr AdditionalData;
            public int AdditionalDataLength;
            public IntPtr Tag;
            public int TagLength;
            public IntPtr MacContext;
            public int MacContextLength, AadLength;
            public ulong DataLength;
            public int Flags;
        }

        [DllImport("bcrypt.dll", CharSet = CharSet.Unicode)]
        private static extern int BCryptOpenAlgorithmProvider(out IntPtr algorithm, string name, string implementation, int flags);
        [DllImport("bcrypt.dll", CharSet = CharSet.Unicode)]
        private static extern int BCryptSetProperty(IntPtr handle, string property, byte[] value, int valueLength, int flags);
        [DllImport("bcrypt.dll")]
        private static extern int BCryptGenerateSymmetricKey(IntPtr algorithm, out IntPtr key, IntPtr keyObject,
            int keyObjectLength, byte[] secret, int secretLength, int flags);
        [DllImport("bcrypt.dll")]
        private static extern int BCryptEncrypt(IntPtr key, byte[] input, int inputLength, ref AuthInfo info, IntPtr iv,
            int ivLength, byte[] output, int outputLength, out int written, int flags);
        [DllImport("bcrypt.dll")]
        private static extern int BCryptDestroyKey(IntPtr key);
        [DllImport("bcrypt.dll")]
        private static extern int BCryptCloseAlgorithmProvider(IntPtr algorithm, int flags);

        private static byte[] Encrypt(byte[] secret, byte[] nonce, byte[] header, byte[] payload)
        {
            IntPtr algorithm = IntPtr.Zero, key = IntPtr.Zero;
            var noncePin = default(GCHandle);
            var headerPin = default(GCHandle);
            var tagPin = default(GCHandle);
            var tag = new byte[16];
            try
            {
                Check(BCryptOpenAlgorithmProvider(out algorithm, "AES", null, 0));
                byte[] mode = Encoding.Unicode.GetBytes("ChainingModeGCM\0");
                Check(BCryptSetProperty(algorithm, "ChainingMode", mode, mode.Length, 0));
                Check(BCryptGenerateSymmetricKey(algorithm, out key, IntPtr.Zero, 0, secret, secret.Length, 0));
                noncePin = GCHandle.Alloc(nonce, GCHandleType.Pinned);
                headerPin = GCHandle.Alloc(header, GCHandleType.Pinned);
                tagPin = GCHandle.Alloc(tag, GCHandleType.Pinned);
                var info = new AuthInfo
                {
                    Size = Marshal.SizeOf(typeof(AuthInfo)), Version = 1,
                    Nonce = noncePin.AddrOfPinnedObject(), NonceLength = nonce.Length,
                    AdditionalData = headerPin.AddrOfPinnedObject(), AdditionalDataLength = header.Length,
                    Tag = tagPin.AddrOfPinnedObject(), TagLength = tag.Length
                };
                var cipher = new byte[payload.Length];
                int written;
                Check(BCryptEncrypt(key, payload, payload.Length, ref info, IntPtr.Zero, 0, cipher, cipher.Length, out written, 0));
                if (written != cipher.Length) throw new CryptographicException("Unexpected AES-GCM output length");
                return Join(cipher, tag);
            }
            finally
            {
                if (tagPin.IsAllocated) tagPin.Free();
                if (headerPin.IsAllocated) headerPin.Free();
                if (noncePin.IsAllocated) noncePin.Free();
                if (key != IntPtr.Zero) BCryptDestroyKey(key);
                if (algorithm != IntPtr.Zero) BCryptCloseAlgorithmProvider(algorithm, 0);
            }
        }

        private static void Check(int status)
        {
            if (status != 0) throw new CryptographicException("Windows AES-GCM: 0x" + status.ToString("X8"));
        }
    }
}
