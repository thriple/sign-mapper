
// Writes a saved firmware copy back to the endoscope (Sunplus 1BCF:2082) and checks it. Same steps as fwupd's
// sunplus-camera plugin (written for the sister camera 1BCF:2CED). Compiled after UvcProbe.cs into restore.ps1.
namespace UvcProbe {

    /** The Sunplus vendor unit's controls, by selector. Results below 0 are errors. */
    public interface ILink {
        uint Length(int selector, out int hr);
        int Read(int selector, byte[] data);
        int Write(int selector, byte[] data);
        void Unlock(bool on);
    }

    class CameraLink : ILink {
        readonly IKsControl ks;
        readonly uint node;
        CameraLink(IKsControl ks, uint node) { this.ks = ks; this.node = node; }

        XuControl Control(int selector, int length) {
            return new XuControl { Ks = ks, Node = node, Set = XuControl.Sunplus, Selector = selector, Length = length };
        }
        public uint Length(int selector, out int hr) { return Control(selector, 0).RawLength(out hr); }
        public int Read(int selector, byte[] data) {
            int hr;
            byte[] b = Control(selector, data.Length).Read(out hr);
            if (b != null) Array.Copy(b, data, data.Length);
            return hr;
        }
        public int Write(int selector, byte[] data) { return Control(selector, data.Length).Write(data); }
        public void Unlock(bool on) { XuControl.Unlocked = on; }

        /** The one connected endoscope, or null with the reason. */
        public static CameraLink Open(int vid, int pid, out string why) {
            Camera found = null;
            foreach (var c in ProbeForm.ListCameras()) {
                if (c.Vid != vid || c.Pid != pid) continue;
                if (found != null) { why = "Two matching cameras are connected. Unplug the other one."; return null; }
                found = c;
            }
            if (found == null) { why = "The endoscope isn't connected (no camera " + vid.ToString("X4") + ":" + pid.ToString("X4") + ")."; return null; }
            object filter;
            try {
                Guid iid = Native.BaseFilter;
                found.Moniker.BindToObject(null, null, ref iid, out filter);
            } catch (Exception ex) { why = "Couldn't open the endoscope (close OBS, the probe and the Camera app): " + ex.Message; return null; }
            var topo = filter as IKsTopologyInfo;
            uint n;
            if (topo != null && topo.get_NumNodes(out n) == 0) {
                for (uint node = 0; node < n; node++) {
                    Guid type, iid = typeof(IKsControl).GUID;
                    IntPtr p;
                    if (topo.get_NodeType(node, out type) != 0 || type != Native.DevSpecificNode) continue;
                    if (topo.CreateNodeInstance(node, ref iid, out p) != 0 || p == IntPtr.Zero) continue;
                    var link = new CameraLink((IKsControl)Marshal.GetObjectForIUnknown(p), node);
                    Marshal.Release(p);
                    if (link.Control(22, 0).QueryLength() == 64) { why = null; return link; }
                }
            }
            why = "The endoscope opened, but its firmware controls didn't answer.";
            return null;
        }
    }

    public class Restorer {
        public const string GoodHash = "4ad945dd96938e9b4ae74051175b9c6afa21b1bef7865bc503bb581397780b42";
        const int Enable = 9, Data = 10, Checksum = 11, Finish = 12;
        readonly ILink link;
        readonly Action<string> say;
        readonly Func<string, string> ask;
        readonly Action<int> wait;

        public Restorer(ILink link, Action<string> say, Func<string, string> ask, Action<int> wait) {
            this.link = link; this.say = say; this.ask = ask; this.wait = wait;
        }

        class Failed : Exception { public Failed(string s) : base(s) { } }

        static void Check(int hr, string what) {
            if (hr < 0) throw new Failed(what + string.Format(" (error 0x{0:X8})", hr));
        }

        public static string Hash(byte[] b) {
            using (var sha = System.Security.Cryptography.SHA256.Create()) return BitConverter.ToString(sha.ComputeHash(b)).Replace("-", "").ToLowerInvariant();
        }

        byte[] ReadAll(int size) {
            byte[] all = new byte[size], c = new byte[64];
            for (int off = 0; off < size; off += 64) {
                Check(link.Write(14, BitConverter.GetBytes(off)), "Reading the firmware failed at " + off.ToString("X4"));
                Check(link.Read(22, c), "Reading the firmware failed at " + off.ToString("X4"));
                Array.Copy(c, 0, all, off, 64);
            }
            return all;
        }

        static int Differences(byte[] a, byte[] b) {
            int n = 0;
            for (int i = 0; i < a.Length; i++) if (a[i] != b[i]) n++;
            return n;
        }

        /** True once the camera holds exactly [image]. Nothing is written until every check passes and the user types WRITE. */
        public bool Run(byte[] image) {
            if (Hash(image) != GoodHash) { say("STOPPED: the firmware file isn't the good copy. Nothing was written."); return false; }
            say("Firmware file: it's the good copy.");
            int chunk;
            try {
                byte[] now = ReadAll(image.Length);
                if (Differences(now, ReadAll(image.Length)) > 0) throw new Failed("Two reads of the camera's firmware don't agree, so the connection isn't reliable");
                int diff = Differences(now, image);
                say("Camera's firmware now: " + (diff == 0 ? "same as the good copy." : diff + " bytes differ from the good copy."));
                int hr;
                uint len = link.Length(Data, out hr);
                say(string.Format("Write control: answers 0x{0:X8}, {1} bytes at a time.", hr, len));
                foreach (int sel in new[] { Enable, Checksum, Finish }) {
                    if (link.Length(sel, out hr) != 1) throw new Failed("Control " + sel + " isn't the expected size");
                }
                if (len < 8 || len > 4096 || image.Length % len != 0) throw new Failed("The write control didn't give a usable size");
                chunk = (int)len;
            } catch (Failed e) { say("STOPPED: " + e.Message + ". Nothing was written."); return false; }

            say("");
            say("All checks passed. Writing takes about a minute. DON'T UNPLUG the endoscope or close this window until it says so.");
            if (ask("Type WRITE and press Enter to start, or just press Enter to leave: ") != "WRITE") { say("Nothing was written."); return false; }
            while (true) {
                try {
                    link.Unlock(true);
                    WriteOnce(image, chunk);
                    say("SUCCESS: the camera's firmware was written and matches the good copy.");
                    return true;
                } catch (Failed e) {
                    say("PROBLEM: " + e.Message + ".");
                    if (link.Write(Enable, new byte[] { 0 }) < 0) say("The camera didn't answer when leaving write mode.");
                } finally { link.Unlock(false); }
                say("DON'T UNPLUG IT YET: the firmware may be half written.");
                if (ask("Type WRITE to try again (recommended), or just press Enter to stop: ") != "WRITE") { say("Stopped after a problem. Send Claude this text before unplugging."); return false; }
            }
        }

        void WriteOnce(byte[] image, int chunk) {
            Check(link.Write(Enable, new byte[] { 1 }), "Couldn't enter write mode");
            wait(200);
            byte[] state = new byte[1], address = { 0x01, 0x25 }; // download state, register 2501
            Check(link.Write(2, address), "Couldn't select the write state");
            Check(link.Read(3, state), "Couldn't read the write state");
            if (state[0] != 0) {
                Check(link.Write(2, address), "Couldn't select the write state");
                Check(link.Write(3, new byte[] { 0 }), "Couldn't clear the write state");
                wait(10);
            }
            byte sum = 0;
            for (int off = 0; off < image.Length; off += chunk) {
                byte[] part = new byte[chunk];
                Array.Copy(image, off, part, 0, chunk);
                Check(link.Write(Data, part), "Writing failed at " + off.ToString("X4"));
                foreach (byte v in part) sum ^= v;
                if (off % 8192 == 0) say("Writing: " + off / 1024 + " of " + image.Length / 1024 + " KB");
                wait(10);
            }
            wait(1000);
            byte[] got = new byte[1];
            Check(link.Read(Checksum, got), "Couldn't read the camera's checksum");
            if (got[0] != sum) throw new Failed(string.Format("The camera's checksum is {0:X2}, expected {1:X2}", got[0], sum));
            Check(link.Write(Finish, new byte[] { 1 }), "Couldn't finish the write");
            say("Written. Reading it back to check...");
            int diff = Differences(ReadAll(image.Length), image);
            if (diff > 0) throw new Failed("Read back: " + diff + " bytes are wrong");
        }

        public static void Main(string folder) {
            string logPath = System.IO.Path.Combine(folder, "restore-log.txt");
            Action<string> say = delegate(string s) {
                Console.WriteLine(s);
                try { System.IO.File.AppendAllText(logPath, s + "\r\n"); } catch (System.IO.IOException) { }
            };
            say("Endoscope firmware restore, " + DateTime.Now);
            string why;
            var link = CameraLink.Open(0x1BCF, 0x2082, out why);
            if (link == null) { say("STOPPED: " + why + " Nothing was written."); return; }
            byte[] image = System.IO.File.ReadAllBytes(System.IO.Path.Combine(folder, "endoscope-firmware-GOOD.bin"));
            var r = new Restorer(link, say, delegate(string q) { Console.Write(q); return (Console.ReadLine() ?? "").Trim(); }, System.Threading.Thread.Sleep);
            if (r.Run(image)) say("Now unplug the endoscope, wait 10 seconds, plug it back in and try the Windows Camera app.");
        }
    }
}
