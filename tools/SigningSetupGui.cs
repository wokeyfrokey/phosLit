using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Text;
using System.Windows.Forms;

namespace PhosLitSigningSetup
{
    // Standalone Windows Forms utility (compiled with the built-in .NET Framework csc.exe).
    // Generates an Android release keystore, base64-encodes it in memory, and helps push
    // the resulting values into GitHub Actions secrets. It never touches Android app source.
    public class MainForm : Form
    {
        // ---- Dark theme palette ----
        private static readonly Color Bg        = Color.FromArgb(24, 24, 28);
        private static readonly Color Panel     = Color.FromArgb(34, 34, 40);
        private static readonly Color PanelLine = Color.FromArgb(56, 56, 66);
        private static readonly Color Fg        = Color.FromArgb(226, 226, 232);
        private static readonly Color FgDim     = Color.FromArgb(150, 150, 160);
        private static readonly Color Accent    = Color.FromArgb(86, 156, 255);
        private static readonly Color AccentHi  = Color.FromArgb(120, 180, 255);
        private static readonly Color OkColor   = Color.FromArgb(96, 200, 120);
        private static readonly Color ErrColor  = Color.FromArgb(240, 110, 110);
        private static readonly Color WarnColor = Color.FromArgb(230, 190, 90);

        // ---- Controls ----
        private TextBox txtKeystorePath;
        private TextBox txtAlias;
        private TextBox txtStorePass;
        private TextBox txtKeyPass;
        private CheckBox chkSamePass;
        private TextBox txtPat;

        private Button btnGenerate;
        private Button btnAutoPush;
        private RichTextBox txtLog;

        // Base64 produced after generation (kept only in memory).
        private string base64Keystore = null;

        private static readonly string[] SecretNames = new string[]
        {
            "KEYSTORE_BASE64",
            "KEYSTORE_PASSWORD",
            "KEY_ALIAS",
            "KEY_PASSWORD",
            "UPDATER_GITHUB_PAT"
        };

        public MainForm()
        {
            BuildUi();
        }

        private void BuildUi()
        {
            Text = "phosLit - Android Release Signing Setup";
            BackColor = Bg;
            ForeColor = Fg;
            Font = new Font("Segoe UI", 9.5f);
            StartPosition = FormStartPosition.CenterScreen;
            MinimumSize = new Size(760, 720);
            Size = new Size(820, 800);
            AutoScroll = true;

            int margin = 20;
            int y = margin;

            var title = MakeLabel("phosLit Signing Setup", 18f, FontStyle.Bold, Fg);
            title.Location = new Point(margin, y);
            title.AutoSize = true;
            Controls.Add(title);
            y += 34;

            var subtitle = MakeLabel("Permanent Android release signing + GitHub Actions secrets. Nothing here commits your keystore.", 9f, FontStyle.Regular, FgDim);
            subtitle.Location = new Point(margin, y);
            subtitle.AutoSize = true;
            Controls.Add(subtitle);
            y += 34;

            // ---------- Keystore settings panel ----------
            var grp = new Panel();
            grp.Location = new Point(margin, y);
            grp.Size = new Size(760, 250);
            grp.BackColor = Panel;
            grp.BorderStyle = BorderStyle.FixedSingle;
            Controls.Add(grp);

            var grpTitle = MakeLabel("Keystore", 12f, FontStyle.Bold, Accent);
            grpTitle.Location = new Point(14, 12);
            grpTitle.AutoSize = true;
            grp.Controls.Add(grpTitle);

            int gx = 14;
            int gy = 44;
            int labelW = 150;
            int fieldX = gx + labelW + 8;
            int fieldW = 430;

            // Keystore path
            grp.Controls.Add(MakeFieldLabel("Keystore save path", gx, gy, labelW));
            txtKeystorePath = MakeTextBox(fieldX, gy - 3, fieldW, false);
            txtKeystorePath.Text = DefaultKeystorePath();
            grp.Controls.Add(txtKeystorePath);
            var btnBrowse = MakeButton("Browse...", fieldX + fieldW + 8, gy - 4, 96);
            btnBrowse.Click += OnBrowse;
            grp.Controls.Add(btnBrowse);
            gy += 34;

            // Alias
            grp.Controls.Add(MakeFieldLabel("Key alias", gx, gy, labelW));
            txtAlias = MakeTextBox(fieldX, gy - 3, fieldW, false);
            txtAlias.Text = "phoslit";
            grp.Controls.Add(txtAlias);
            gy += 34;

            // Keystore password
            grp.Controls.Add(MakeFieldLabel("Keystore password", gx, gy, labelW));
            txtStorePass = MakeTextBox(fieldX, gy - 3, fieldW, true);
            grp.Controls.Add(txtStorePass);
            gy += 34;

            // Key password
            grp.Controls.Add(MakeFieldLabel("Key password", gx, gy, labelW));
            txtKeyPass = MakeTextBox(fieldX, gy - 3, fieldW, true);
            grp.Controls.Add(txtKeyPass);
            var lblKeyHint = MakeLabel("leave blank to mirror keystore", 8f, FontStyle.Italic, FgDim);
            lblKeyHint.Location = new Point(fieldX + fieldW + 8, gy);
            lblKeyHint.AutoSize = true;
            grp.Controls.Add(lblKeyHint);
            gy += 30;

            // Same password checkbox
            chkSamePass = new CheckBox();
            chkSamePass.Text = "Same as Keystore Password";
            chkSamePass.Checked = true;
            chkSamePass.ForeColor = Fg;
            chkSamePass.BackColor = Panel;
            chkSamePass.Location = new Point(fieldX, gy);
            chkSamePass.AutoSize = true;
            chkSamePass.CheckedChanged += OnSamePassChanged;
            grp.Controls.Add(chkSamePass);
            gy += 34;

            // Optional PAT
            grp.Controls.Add(MakeFieldLabel("GitHub PAT (optional)", gx, gy, labelW));
            txtPat = MakeTextBox(fieldX, gy - 3, fieldW, true);
            grp.Controls.Add(txtPat);
            var lblPatHint = MakeLabel("repo-scoped fine-grained PAT for UPDATER_GITHUB_PAT", 8f, FontStyle.Italic, FgDim);
            lblPatHint.Location = new Point(fieldX + fieldW + 8, gy);
            lblPatHint.AutoSize = true;
            grp.Controls.Add(lblPatHint);

            y += grp.Height + 16;

            // ---------- Action buttons ----------
            btnGenerate = MakeButton("Generate Keystore & Base64", margin, y, 280);
            btnGenerate.Height = 40;
            btnGenerate.BackColor = Accent;
            btnGenerate.FlatAppearance.BorderSize = 0;
            btnGenerate.Click += OnGenerate;
            Controls.Add(btnGenerate);

            btnAutoPush = MakeButton("Auto-Push to GitHub Secrets (gh CLI)", margin + 300, y, 320);
            btnAutoPush.Height = 40;
            btnAutoPush.BackColor = Panel;
            btnAutoPush.ForeColor = Fg;
            btnAutoPush.FlatAppearance.BorderColor = PanelLine;
            btnAutoPush.Click += OnAutoPush;
            Controls.Add(btnAutoPush);

            y += 40 + 18;

            // ---------- Secrets panel ----------
            var secPanel = new Panel();
            secPanel.Location = new Point(margin, y);
            secPanel.Size = new Size(760, 224);
            secPanel.BackColor = Panel;
            secPanel.BorderStyle = BorderStyle.FixedSingle;
            Controls.Add(secPanel);

            var secTitle = MakeLabel("GitHub Actions Secrets", 12f, FontStyle.Bold, Accent);
            secTitle.Location = new Point(14, 12);
            secTitle.AutoSize = true;
            secPanel.Controls.Add(secTitle);

            var secHint = MakeLabel("Copy each value or use Auto-Push. Values are held only in memory.", 8.5f, FontStyle.Regular, FgDim);
            secHint.Location = new Point(14, 36);
            secHint.AutoSize = true;
            secPanel.Controls.Add(secHint);

            int sy = 62;
            for (int i = 0; i < SecretNames.Length; i++)
            {
                string name = SecretNames[i];
                var lbl = MakeFieldLabel(name, 14, sy + 4, 220);
                lbl.Font = new Font("Consolas", 10f);
                secPanel.Controls.Add(lbl);

                var copy = MakeButton("Copy", 250, sy, 90);
                string captured = name;
                copy.Click += delegate { OnCopySecret(captured); };
                secPanel.Controls.Add(copy);

                var status = MakeLabel("", 8.5f, FontStyle.Regular, FgDim);
                status.Location = new Point(350, sy + 6);
                status.AutoSize = true;
                status.Tag = "status:" + name;
                secPanel.Controls.Add(status);

                sy += 30;
            }

            y += secPanel.Height + 16;

            // ---------- Log ----------
            var logTitle = MakeLabel("Status Log", 11f, FontStyle.Bold, Accent);
            logTitle.Location = new Point(margin, y);
            logTitle.AutoSize = true;
            Controls.Add(logTitle);
            y += 26;

            txtLog = new RichTextBox();
            txtLog.Location = new Point(margin, y);
            txtLog.Size = new Size(760, 190);
            txtLog.ReadOnly = true;
            txtLog.ScrollBars = RichTextBoxScrollBars.Vertical;
            txtLog.BackColor = Color.FromArgb(18, 18, 22);
            txtLog.ForeColor = Fg;
            txtLog.Font = new Font("Consolas", 9f);
            txtLog.BorderStyle = BorderStyle.FixedSingle;
            Controls.Add(txtLog);
            y += 190 + 12;

            var warn = MakeLabel("IMPORTANT: Back up your .jks file in a safe place. If it is lost, you can never update the app on the Play Store. Never commit or share the keystore or its passwords.", 9f, FontStyle.Bold, WarnColor);
            warn.Location = new Point(margin, y);
            warn.MaximumSize = new Size(760, 0);
            warn.AutoSize = true;
            Controls.Add(warn);
        }

        // ================= Helpers =================

        private Label MakeLabel(string text, float size, FontStyle style, Color color)
        {
            var l = new Label();
            l.Text = text;
            l.ForeColor = color;
            l.BackColor = Color.Transparent;
            l.Font = new Font("Segoe UI", size, style);
            return l;
        }

        private Label MakeFieldLabel(string text, int x, int y, int w)
        {
            var l = MakeLabel(text, 9.5f, FontStyle.Regular, Fg);
            l.Location = new Point(x, y);
            l.Size = new Size(w, 22);
            return l;
        }

        private TextBox MakeTextBox(int x, int y, int w, bool masked)
        {
            var t = new TextBox();
            t.Location = new Point(x, y);
            t.Size = new Size(w, 24);
            t.BackColor = Color.FromArgb(28, 28, 34);
            t.ForeColor = Fg;
            t.BorderStyle = BorderStyle.FixedSingle;
            if (masked)
            {
                t.UseSystemPasswordChar = true;
            }
            return t;
        }

        private Button MakeButton(string text, int x, int y, int w)
        {
            var b = new Button();
            b.Text = text;
            b.Location = new Point(x, y);
            b.Size = new Size(w, 26);
            b.FlatStyle = FlatStyle.Flat;
            b.BackColor = Panel;
            b.ForeColor = Fg;
            b.FlatAppearance.BorderColor = PanelLine;
            b.UseVisualStyleBackColor = false;
            return b;
        }

        private string DefaultKeystorePath()
        {
            string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "phoslit-keys");
            return Path.Combine(dir, "phoslit.jks");
        }

        private void Log(string msg)
        {
            Log(msg, Fg);
        }

        private void Log(string msg, Color color)
        {
            if (txtLog.InvokeRequired)
            {
                txtLog.BeginInvoke(new Action<string, Color>(Log), msg, color);
                return;
            }
            txtLog.SelectionStart = txtLog.TextLength;
            txtLog.SelectionLength = 0;
            txtLog.SelectionColor = color;
            txtLog.AppendText("[" + DateTime.Now.ToString("HH:mm:ss") + "] " + msg + Environment.NewLine);
            txtLog.SelectionColor = txtLog.ForeColor;
            txtLog.ScrollToCaret();
        }

        private void OnBrowse(object sender, EventArgs e)
        {
            using (var dlg = new SaveFileDialog())
            {
                dlg.Title = "Choose where to save the keystore";
                dlg.Filter = "Keystore files (*.jks)|*.jks|All files (*.*)|*.*";
                dlg.FileName = "phoslit.jks";
                dlg.DefaultExt = "jks";
                try
                {
                    string cur = txtKeystorePath.Text;
                    if (!string.IsNullOrEmpty(cur))
                    {
                        dlg.InitialDirectory = Path.GetDirectoryName(cur);
                        dlg.FileName = Path.GetFileName(cur);
                    }
                }
                catch { }

                if (dlg.ShowDialog(this) == DialogResult.OK)
                {
                    txtKeystorePath.Text = dlg.FileName;
                }
            }
        }

        private void OnSamePassChanged(object sender, EventArgs e)
        {
            if (chkSamePass.Checked)
            {
                txtKeyPass.Text = txtStorePass.Text;
                txtKeyPass.Enabled = false;
            }
            else
            {
                txtKeyPass.Enabled = true;
            }
        }

        private string EffectiveKeyPassword()
        {
            if (chkSamePass.Checked) return txtStorePass.Text;
            if (!string.IsNullOrEmpty(txtKeyPass.Text)) return txtKeyPass.Text;
            return txtStorePass.Text;
        }

        // Locate keytool.exe across PATH, JAVA_HOME, Android Studio JBR, and common JDK folders.
        private string FindKeytool()
        {
            List<string> candidates = new List<string>();

            // PATH
            string pathVar = Environment.GetEnvironmentVariable("PATH") ?? "";
            foreach (string p in pathVar.Split(';'))
            {
                if (string.IsNullOrWhiteSpace(p)) continue;
                try { candidates.Add(Path.Combine(p.Trim(), "keytool.exe")); } catch { }
            }

            // JAVA_HOME
            string javaHome = Environment.GetEnvironmentVariable("JAVA_HOME");
            if (!string.IsNullOrWhiteSpace(javaHome))
            {
                candidates.Add(Path.Combine(javaHome, "bin", "keytool.exe"));
            }

            // Android Studio bundled JBR
            candidates.Add(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles),
                "Android", "Android Studio", "jbr", "bin", "keytool.exe"));
            candidates.Add(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles),
                "Android", "Android Studio", "jre", "bin", "keytool.exe"));
            candidates.Add(@"C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe");
            candidates.Add(@"C:\Program Files\Android\Android Studio\jre\bin\keytool.exe");

            // Common JDK install folders
            string programFiles = Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles);
            candidates.Add(@"C:\Program Files\Eclipse Adoptium");
            string[] jdkRoots = new string[]
            {
                Path.Combine(programFiles, "Eclipse Adoptium"),
                Path.Combine(programFiles, "Java"),
                Path.Combine(programFiles, "Microsoft"),
                Path.Combine(programFiles, "Amazon Corretto"),
                Path.Combine(programFiles, "Zulu"),
                @"C:\Program Files (x86)\Java"
            };
            foreach (string root in jdkRoots)
            {
                if (Directory.Exists(root))
                {
                    try
                    {
                        foreach (string sub in Directory.GetDirectories(root))
                        {
                            candidates.Add(Path.Combine(sub, "bin", "keytool.exe"));
                        }
                    }
                    catch { }
                }
            }

            foreach (string c in candidates)
            {
                try
                {
                    if (!string.IsNullOrEmpty(c) && File.Exists(c)) return c;
                }
                catch { }
            }
            return null;
        }

        // ================= Actions =================

        private void OnGenerate(object sender, EventArgs e)
        {
            base64Keystore = null;

            string path = (txtKeystorePath.Text ?? "").Trim();
            string alias = (txtAlias.Text ?? "").Trim();
            string storePass = txtStorePass.Text ?? "";
            string keyPass = EffectiveKeyPassword();

            if (string.IsNullOrEmpty(path))
            {
                Log("Keystore path is empty.", ErrColor);
                return;
            }
            if (string.IsNullOrEmpty(alias))
            {
                Log("Key alias is empty.", ErrColor);
                return;
            }
            if (string.IsNullOrEmpty(storePass) || storePass.Length < 6)
            {
                Log("Keystore password must be at least 6 characters.", ErrColor);
                return;
            }
            if (string.IsNullOrEmpty(keyPass) || keyPass.Length < 6)
            {
                Log("Key password must be at least 6 characters.", ErrColor);
                return;
            }

            Log("Locating keytool.exe ...", FgDim);
            string keytool = FindKeytool();
            if (keytool == null)
            {
                Log("keytool.exe NOT found. Install Android Studio or a JDK, or set JAVA_HOME, then retry.", ErrColor);
                return;
            }
            Log("Found keytool: " + keytool, OkColor);

            if (File.Exists(path))
            {
                Log("A keystore already exists at that path. It will NOT be overwritten by keytool; delete it first to regenerate.", WarnColor);
            }

            try
            {
                string dir = Path.GetDirectoryName(path);
                if (!string.IsNullOrEmpty(dir) && !Directory.Exists(dir))
                {
                    Directory.CreateDirectory(dir);
                    Log("Created directory: " + dir, OkColor);
                }
            }
            catch (Exception ex)
            {
                Log("Could not create directory: " + ex.Message, ErrColor);
                return;
            }

            // Build keytool arguments.
            string args = "-genkeypair -v " +
                "-keystore \"" + path + "\" " +
                "-keyalg RSA -keysize 2048 -validity 10000 " +
                "-alias \"" + alias + "\" " +
                "-storepass \"" + storePass + "\" " +
                "-keypass \"" + keyPass + "\" " +
                "-dname \"CN=phosLit, O=Personal, C=PH\"";

            Log("Generating keystore ...", FgDim);
            int exit;
            string stdout;
            string stderr;
            if (!RunProcess(keytool, args, null, out exit, out stdout, out stderr))
            {
                Log("Failed to run keytool.", ErrColor);
                return;
            }

            if (!string.IsNullOrEmpty(stdout))
            {
                foreach (string line in stdout.Split(new string[] { "\r\n", "\n" }, StringSplitOptions.RemoveEmptyEntries))
                {
                    Log("  " + line, FgDim);
                }
            }

            if (exit != 0)
            {
                Log("keytool exited with code " + exit, ErrColor);
                if (!string.IsNullOrEmpty(stderr))
                {
                    foreach (string line in stderr.Split(new string[] { "\r\n", "\n" }, StringSplitOptions.RemoveEmptyEntries))
                    {
                        Log("  " + line, ErrColor);
                    }
                }
                return;
            }

            if (!File.Exists(path))
            {
                Log("keytool reported success but no keystore file was produced.", ErrColor);
                return;
            }
            Log("Keystore created: " + path, OkColor);

            // Base64 encode in memory.
            try
            {
                byte[] bytes = File.ReadAllBytes(path);
                base64Keystore = Convert.ToBase64String(bytes);
                Log("Base64 encoded " + bytes.Length + " bytes (" + base64Keystore.Length + " chars) into memory.", OkColor);
            }
            catch (Exception ex)
            {
                Log("Could not read keystore for base64: " + ex.Message, ErrColor);
                return;
            }

            EnsureGitignore();
            RefreshSecretStatus();

            Log("Done. Use 'Copy' next to KEYSTORE_BASE64, or click Auto-Push.", OkColor);
        }

        private void OnCopySecret(string name)
        {
            string value = ResolveSecretValue(name);
            if (value == null)
            {
                Log("No value available for " + name + ". " + MissingHint(name), ErrColor);
                return;
            }
            if (value.Length == 0)
            {
                Log("Value for " + name + " is empty - fill in the field first.", WarnColor);
                return;
            }

            try
            {
                Clipboard.SetText(value);
                Log("Copied " + name + " (" + value.Length + " chars) to clipboard.", OkColor);
            }
            catch (Exception ex)
            {
                Log("Clipboard failed for " + name + ": " + ex.Message, ErrColor);
            }
        }

        private void OnAutoPush(object sender, EventArgs e)
        {
            if (base64Keystore == null)
            {
                Log("Generate the keystore first before pushing secrets.", WarnColor);
                return;
            }

            Log("Checking for gh CLI ...", FgDim);
            string gh = FindGh();
            if (gh == null)
            {
                Log("gh CLI not found. Install GitHub CLI (https://cli.github.com) and log in, or use the Copy buttons.", ErrColor);
                return;
            }
            Log("Found gh: " + gh, OkColor);

            // Verify auth status (best-effort).
            int exit;
            string stdout;
            string stderr;
            if (RunProcess(gh, "auth status", null, out exit, out stdout, out stderr))
            {
                if (exit != 0)
                {
                    Log("gh is not authenticated. Run 'gh auth login' first.", ErrColor);
                    string msg = (stdout + " " + stderr).Trim();
                    if (!string.IsNullOrEmpty(msg)) Log("  " + msg, FgDim);
                    return;
                }
                Log("gh is authenticated.", OkColor);
            }
            else
            {
                Log("Could not run gh auth status.", ErrColor);
                return;
            }

            Log("Pushing secrets via gh secret set (values sent over stdin, never shell history) ...", FgDim);
            int pushed = 0;
            int skipped = 0;
            foreach (string name in SecretNames)
            {
                string value = ResolveSecretValue(name);
                if (string.IsNullOrEmpty(value))
                {
                    Log("  Skipping " + name + " (" + MissingHint(name) + ")", WarnColor);
                    skipped++;
                    continue;
                }

                // gh secret set NAME reads the value from stdin when no --value is given.
                int code;
                string so;
                string se;
                if (RunProcess(gh, "secret set " + name, value, out code, out so, out se))
                {
                    if (code == 0)
                    {
                        Log("  Set " + name, OkColor);
                        pushed++;
                    }
                    else
                    {
                        Log("  Failed " + name + " (exit " + code + ")", ErrColor);
                        string m = (so + " " + se).Trim();
                        if (!string.IsNullOrEmpty(m)) Log("    " + m, ErrColor);
                    }
                }
                else
                {
                    Log("  Could not run gh for " + name, ErrColor);
                }
            }

            Log("Auto-Push finished. Pushed " + pushed + ", skipped " + skipped + ".", OkColor);
            Log("Note: run this from a folder that is inside your phosLit git repo so gh targets the correct repository.", FgDim);
        }

        // ================= Secret resolution =================

        private string ResolveSecretValue(string name)
        {
            switch (name)
            {
                case "KEYSTORE_BASE64":
                    return base64Keystore;
                case "KEYSTORE_PASSWORD":
                    return txtStorePass.Text;
                case "KEY_ALIAS":
                    return (txtAlias.Text ?? "").Trim();
                case "KEY_PASSWORD":
                    return EffectiveKeyPassword();
                case "UPDATER_GITHUB_PAT":
                    return txtPat.Text;
                default:
                    return null;
            }
        }

        private string MissingHint(string name)
        {
            if (name == "KEYSTORE_BASE64") return "generate the keystore first";
            if (name == "UPDATER_GITHUB_PAT") return "no PAT entered";
            return "field is empty";
        }

        private void RefreshSecretStatus()
        {
            // Update per-secret labels in the secrets panel.
            foreach (Control c in Controls)
            {
                if (c is Panel)
                {
                    foreach (Control inner in c.Controls)
                    {
                        if (inner is Label && inner.Tag != null && inner.Tag.ToString().StartsWith("status:"))
                        {
                            string name = inner.Tag.ToString().Substring("status:".Length);
                            string value = ResolveSecretValue(name);
                            if (!string.IsNullOrEmpty(value))
                            {
                                ((Label)inner).Text = "value ready";
                                ((Label)inner).ForeColor = OkColor;
                            }
                            else
                            {
                                ((Label)inner).Text = "";
                            }
                        }
                    }
                }
            }
        }

        private string FindGh()
        {
            string pathVar = Environment.GetEnvironmentVariable("PATH") ?? "";
            foreach (string p in pathVar.Split(';'))
            {
                if (string.IsNullOrWhiteSpace(p)) continue;
                try
                {
                    string cand = Path.Combine(p.Trim(), "gh.exe");
                    if (File.Exists(cand)) return cand;
                }
                catch { }
            }
            string[] known = new string[]
            {
                @"C:\Program Files\GitHub CLI\gh.exe",
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs", "GitHub CLI", "gh.exe")
            };
            foreach (string k in known)
            {
                if (File.Exists(k)) return k;
            }
            return null;
        }

        // ================= .gitignore safety =================

        private void EnsureGitignore()
        {
            try
            {
                string repoRoot = FindRepoRoot();
                if (repoRoot == null)
                {
                    Log("Could not locate repo root for .gitignore update.", WarnColor);
                    return;
                }
                string gitignore = Path.Combine(repoRoot, ".gitignore");
                List<string> lines = new List<string>();
                if (File.Exists(gitignore))
                {
                    lines.AddRange(File.ReadAllLines(gitignore));
                }

                string[] required = new string[] { "*.jks", "*.keystore", "tools/*.exe" };
                int added = 0;
                foreach (string entry in required)
                {
                    bool present = false;
                    foreach (string l in lines)
                    {
                        if (l.Trim() == entry) { present = true; break; }
                    }
                    if (!present)
                    {
                        lines.Add(entry);
                        added++;
                    }
                }

                if (added > 0)
                {
                    File.WriteAllLines(gitignore, lines.ToArray(), new UTF8Encoding(false));
                    Log("Updated .gitignore with " + added + " missing entr" + (added == 1 ? "y" : "ies") + ".", OkColor);
                }
                else
                {
                    Log(".gitignore already ignores the keystore and tools/*.exe.", FgDim);
                }
            }
            catch (Exception ex)
            {
                Log("Could not update .gitignore: " + ex.Message, ErrColor);
            }
        }

        private string FindRepoRoot()
        {
            // Prefer walking up from the keystore path, then from the executable folder.
            string[] seeds = new string[]
            {
                txtKeystorePath != null ? Path.GetDirectoryName(txtKeystorePath.Text) : null,
                Application.StartupPath
            };
            foreach (string seed in seeds)
            {
                if (string.IsNullOrEmpty(seed)) continue;
                try
                {
                    DirectoryInfo di = new DirectoryInfo(seed);
                    while (di != null)
                    {
                        if (Directory.Exists(Path.Combine(di.FullName, ".git")))
                        {
                            return di.FullName;
                        }
                        di = di.Parent;
                    }
                }
                catch { }
            }
            return null;
        }

        // ================= Process runner =================

        // Runs a process silently. If stdinData is non-null it is piped to the process stdin.
        private bool RunProcess(string exe, string args, string stdinData, out int exitCode, out string stdout, out string stderr)
        {
            exitCode = -1;
            stdout = "";
            stderr = "";
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo();
                psi.FileName = exe;
                psi.Arguments = args;
                psi.UseShellExecute = false;
                psi.CreateNoWindow = true;
                psi.RedirectStandardOutput = true;
                psi.RedirectStandardError = true;
                psi.RedirectStandardInput = (stdinData != null);

                using (Process proc = new Process())
                {
                    proc.StartInfo = psi;
                    proc.Start();

                    if (stdinData != null)
                    {
                        using (StreamWriter sw = proc.StandardInput)
                        {
                            sw.Write(stdinData);
                            sw.Flush();
                        }
                    }

                    stdout = proc.StandardOutput.ReadToEnd();
                    stderr = proc.StandardError.ReadToEnd();
                    proc.WaitForExit();
                    exitCode = proc.ExitCode;
                }
                return true;
            }
            catch (Exception ex)
            {
                stderr = ex.Message;
                return false;
            }
        }
    }

    internal static class Program
    {
        [STAThread]
        public static void Main()
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.Run(new MainForm());
        }
    }
}
