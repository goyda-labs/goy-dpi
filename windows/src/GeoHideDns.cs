using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;

namespace GoyDPI
{
    internal static class GeoHideDns
    {
        private const string Endpoint = "https://eu.geohide.ru/dns-query";
        internal const string Servers = "5.175.161.3, 5.175.161.40";

        internal static IPAddress[] ResolveIPv4(string host, int timeout)
        {
            return ResolveHttps(host, timeout, Endpoint, CancellationToken.None);
        }

        internal static IPAddress[] ResolveHttps(string host, int timeout, string endpoint, CancellationToken cancel)
        {
            byte[] query = CreateQuery(host);
            string encoded = Convert.ToBase64String(query).TrimEnd('=').Replace('+', '-').Replace('/', '_');
            var request = (HttpWebRequest)WebRequest.Create(endpoint + "?dns=" + encoded);
            request.Accept = "application/dns-message";
            request.AllowAutoRedirect = false;
            request.Timeout = request.ReadWriteTimeout = timeout;
            try
            {
                using (cancel.Register(request.Abort))
                using (var deadline = new Timer(_ => request.Abort(), null, timeout, Timeout.Infinite))
                using (var response = (HttpWebResponse)request.GetResponse())
                using (var input = response.GetResponseStream())
                using (var output = new MemoryStream())
                {
                    if (response.ContentType == null ||
                        !response.ContentType.StartsWith("application/dns-message", StringComparison.OrdinalIgnoreCase))
                        throw new InvalidDataException();
                    var buffer = new byte[2048];
                    int count;
                    while ((count = input.Read(buffer, 0, buffer.Length)) > 0)
                    {
                        if (output.Length + count > 65535) throw new InvalidDataException();
                        output.Write(buffer, 0, count);
                    }
                    return ParseAnswer(output.ToArray(), query);
                }
            }
            catch (WebException ex)
            {
                if (ex.Response != null) ex.Response.Close();
                return new IPAddress[0];
            }
            catch (IOException) { return new IPAddress[0]; }
            catch (InvalidDataException) { return new IPAddress[0]; }
        }

        internal static IPAddress[] ResolveUdp(string host, int timeout, string server, int port = 53,
            CancellationToken cancellation = default(CancellationToken), IPAddress sourceAddress = null,
            int interfaceIndex = 0, Action<string> onFailure = null)
        {
            byte[] query = CreateQuery(host);
            var id = new byte[2];
            using (var random = RandomNumberGenerator.Create()) random.GetBytes(id);
            Buffer.BlockCopy(id, 0, query, 0, id.Length);
            string stage = "сокет";
            try
            {
                var address = IPAddress.Parse(server);
                using (var socket = new Socket(address.AddressFamily, SocketType.Dgram, ProtocolType.Udp))
                using (cancellation.Register(socket.Close))
                {
                    socket.ReceiveTimeout = socket.SendTimeout = timeout;
                    if (sourceAddress != null)
                    {
                        stage = "выбор интерфейса";
                        // WinSock IP_UNICAST_IF (31) takes an IPv4 interface index in network byte order.
                        socket.SetSocketOption(SocketOptionLevel.IP, (SocketOptionName)31,
                            IPAddress.HostToNetworkOrder(interfaceIndex));
                        stage = "привязка адреса";
                        socket.Bind(new IPEndPoint(sourceAddress, 0));
                    }
                    stage = "подключение";
                    socket.Connect(address, port);
                    stage = "отправка";
                    socket.Send(query);
                    var packet = new byte[4096];
                    stage = "приём";
                    int size = socket.Receive(packet);
                    Array.Resize(ref packet, size);
                    var answers = ParseAnswer(packet, query);
                    if (answers.Length == 0 && onFailure != null)
                    {
                        if (size < 12 || ReadWord(packet, 0) != ReadWord(query, 0))
                            onFailure("некорректный ответ DNS");
                        else if ((packet[3] & 15) != 0)
                            onFailure("ответ DNS RCODE " + (packet[3] & 15));
                        else
                            onFailure("ответ без принятой записи IPv4");
                    }
                    return answers;
                }
            }
            catch (SocketException ex)
            {
                if (onFailure != null && !cancellation.IsCancellationRequested)
                    onFailure(stage + " " + ex.SocketErrorCode);
                return new IPAddress[0];
            }
            catch (ObjectDisposedException) { return new IPAddress[0]; }
            catch (InvalidDataException)
            {
                if (onFailure != null) onFailure("некорректный ответ DNS");
                return new IPAddress[0];
            }
        }

        internal static IPAddress[] ResolveTls(string host, int timeout, Uri endpoint, CancellationToken cancellation)
        {
            byte[] query = CreateQuery(host);
            try
            {
                using (var client = new TcpClient())
                using (cancellation.Register(client.Close))
                using (var deadline = new Timer(_ => client.Close(), null, timeout, Timeout.Infinite))
                {
                    if (!client.ConnectAsync(endpoint.DnsSafeHost, endpoint.Port < 0 ? 853 : endpoint.Port).Wait(timeout))
                        return new IPAddress[0];
                    client.ReceiveTimeout = client.SendTimeout = timeout;
                    using (var tls = new SslStream(client.GetStream()))
                    {
                        tls.AuthenticateAsClient(endpoint.DnsSafeHost);
                        tls.WriteByte((byte)(query.Length >> 8));
                        tls.WriteByte((byte)query.Length);
                        tls.Write(query, 0, query.Length);
                        var reader = new BinaryReader(tls);
                        int length = (reader.ReadByte() << 8) | reader.ReadByte();
                        return ParseAnswer(reader.ReadBytes(length), query);
                    }
                }
            }
            catch (IOException) { return new IPAddress[0]; }
            catch (SocketException) { return new IPAddress[0]; }
            catch (System.Security.Authentication.AuthenticationException) { return new IPAddress[0]; }
            catch (InvalidOperationException) { return new IPAddress[0]; }
            catch (AggregateException) { return new IPAddress[0]; }
        }

        private static byte[] CreateQuery(string host)
        {
            if (host.Length > 253 || Uri.CheckHostName(host) != UriHostNameType.Dns) throw new InvalidDataException();
            var question = new List<byte> { 0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0 };
            foreach (string label in host.Split('.'))
            {
                if (label.Length == 0 || label.Length > 63) throw new InvalidDataException();
                question.Add((byte)label.Length);
                question.AddRange(Encoding.ASCII.GetBytes(label));
            }
            question.AddRange(new byte[] { 0, 0, 1, 0, 1 });
            return question.ToArray();
        }

        internal static IPAddress[] ParseAnswer(byte[] response, byte[] query)
        {
            if (response.Length < query.Length || ReadWord(response, 0) != ReadWord(query, 0) ||
                (response[2] & 0x82) != 0x80 || (response[3] & 0x0f) != 0 || ReadWord(response, 4) != 1)
                return new IPAddress[0];
            for (int i = 12; i < query.Length; i++)
                if (response[i] != query[i]) return new IPAddress[0];
            int offset = query.Length;
            var addresses = new List<IPAddress>();
            int total = ReadWord(response, 6);
            for (int i = 0; i < total; i++)
            {
                if (!SkipName(response, ref offset) || offset + 10 > response.Length) throw new InvalidDataException();
                int type = ReadWord(response, offset), klass = ReadWord(response, offset + 2);
                int length = ReadWord(response, offset + 8);
                offset += 10;
                if (length > response.Length - offset) throw new InvalidDataException();
                if (type == 1 && klass == 1 && length == 4)
                {
                    var address = new IPAddress(new[] { response[offset], response[offset + 1], response[offset + 2], response[offset + 3] });
                    if (!addresses.Contains(address)) addresses.Add(address);
                }
                offset += length;
            }
            return addresses.ToArray();
        }

        private static bool SkipName(byte[] packet, ref int offset)
        {
            while (offset < packet.Length)
            {
                int size = packet[offset++];
                if (size == 0) return true;
                if ((size & 0xc0) == 0xc0) return offset++ < packet.Length;
                if (size > 63 || size > packet.Length - offset) return false;
                offset += size;
            }
            return false;
        }

        private static int ReadWord(byte[] packet, int offset)
        {
            return (packet[offset] << 8) | packet[offset + 1];
        }
    }
}
