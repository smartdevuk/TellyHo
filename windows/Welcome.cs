using System.Diagnostics;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Media;

namespace TellyHo;

public partial class Shell
{
    void Welcome()
    {
        var backdrop = new Border
        {
            Background = new ImageBrush(Art.Local("home"))
            {
                Stretch = Stretch.UniformToFill, AlignmentX = AlignmentX.Right, AlignmentY = AlignmentY.Top,
                Viewbox = new Rect(.06, 0, .94, .80)
            },
            OpacityMask = new RadialGradientBrush
            {
                Center = new Point(.76, .34), GradientOrigin = new Point(.76, .34),
                RadiusX = .47, RadiusY = .67,
                GradientStops =
                {
                    new GradientStop(Colors.White, .32),
                    new GradientStop(Color.FromArgb(158, 255, 255, 255), .65),
                    new GradientStop(Colors.Transparent, .98)
                }
            },
            IsHitTestVisible = false,
            HorizontalAlignment = HorizontalAlignment.Right,
            MaxWidth = 1240
        };
        Page.Children.Add(backdrop);
        var content = new StackPanel { MaxWidth = 525, HorizontalAlignment = HorizontalAlignment.Left };
        var scroll = new ScrollViewer
        {
            Content = content, VerticalContentAlignment = VerticalAlignment.Center,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto, HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
            Focusable = false
        };
        Page.Children.Add(scroll);
        var title = Label("Connect your library", 41, White, true);
        title.FontWeight = FontWeights.Bold;
        content.Children.Add(title);
        var intro = Text("Choose a provider to get started. You can add more in Settings.", 16);
        intro.Margin = new Thickness(0, 7, 0, 24);
        content.Children.Add(intro);
        Button Choice(string kind, string glyph, string description)
        {
            var choice = ButtonFor("", () => EditSource(kindToAdd: kind));
            choice.HorizontalAlignment = HorizontalAlignment.Stretch;
            choice.HorizontalContentAlignment = HorizontalAlignment.Stretch;
            choice.Background = BrushOf("#ED121D29");
            choice.BorderBrush = BrushOf("#2B414E");
            choice.Margin = new Thickness(0, 0, 0, 10);
            choice.Padding = new Thickness(14, 10, 17, 10);
            var row = new DockPanel();
            SettingsIcon(row, glyph);
            var arrow = Icon("\uE76C", 14);
            arrow.Foreground = Mint;
            DockPanel.SetDock(arrow, Dock.Right);
            row.Children.Add(arrow);
            var labels = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
            labels.Children.Add(Label(SourceKind(kind), 17, White, true));
            var detail = Label(description, 14, Muted);
            detail.FontWeight = FontWeights.Normal;
            detail.Margin = new Thickness(0, 3, 8, 0);
            labels.Children.Add(detail);
            row.Children.Add(labels);
            choice.Content = row;
            AutomationProperties.SetAutomationId(choice, "Connect" + kind);
            AutomationProperties.SetName(choice, SourceKind(kind) + ", " + description);
            content.Children.Add(choice);
            return choice;
        }
        var first = Choice("Xtream", "\uE7F4", "Server address, username and password");
        Choice("M3U", "\uE8FD", "Playlist link and optional XMLTV guide");
        Choice("Plex", "\uE8B2", "Sign in with Plex and choose your profile");
        var privacy = Row();
        privacy.Margin = new Thickness(1, 8, 0, 0);
        var padlock = Icon("\uE72E", 14);
        padlock.Foreground = Mint;
        privacy.Children.Add(padlock);
        privacy.Children.Add(Label("   Connection details are encrypted on this PC.", 13, Muted));
        content.Children.Add(privacy);
        if (!VideoSurface.VlcInstalled)
        {
            var prompt = VlcPrompt();
            prompt.Margin = new Thickness(0, 18, 0, 0);
            content.Children.Add(prompt);
        }
        void Fit()
        {
            var compact = Page.ActualHeight < 570;
            scroll.Padding = new Thickness(0, Math.Clamp((Page.ActualHeight - 525) * .45, 0, 195), 0, 0);
            title.FontSize = compact ? 34 : 41;
            content.Margin = new Thickness(Math.Clamp(Page.ActualWidth * .075, 36, 155), compact ? 14 : 32, 32, compact ? 14 : 32);
            backdrop.Width = Math.Min(Page.ActualWidth * .89, Math.Max(Page.ActualHeight * 1.48, Page.ActualWidth * .72));
            intro.Margin = new Thickness(0, 7, 0, compact ? 16 : 24);
        }
        scroll.SizeChanged += (_, _) => Fit();
        Fit();
        first.Loaded += (_, _) => { if (view == "Welcome" && IsActive) first.Focus(); };
    }

    Border VlcPrompt()
    {
        var line = new DockPanel();
        var getVlc = ButtonFor("Get VLC", () =>
        {
            try { Process.Start(new ProcessStartInfo("https://www.videolan.org/vlc/download-windows.html") { UseShellExecute = true })?.Dispose(); }
            catch (Exception) { Toast("Visit videolan.org to download VLC for Windows."); }
        }, "Flat", "Open the official VideoLAN website");
        getVlc.Foreground = Mint;
        getVlc.VerticalAlignment = VerticalAlignment.Center;
        DockPanel.SetDock(getVlc, Dock.Right);
        line.Children.Add(getVlc);
        var guidance = Text("Playback needs 64-bit VLC 3. Install it in Program Files, then restart Telly Ho!", 14, Attention);
        guidance.Margin = new Thickness(0, 0, 10, 0);
        line.Children.Add(guidance);
        return SettingsCard(line);
    }
}
