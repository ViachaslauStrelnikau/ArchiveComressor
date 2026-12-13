package archivecompressor.ui;

import javax.swing.UIManager;
import java.awt.EventQueue;
import java.util.Objects;

public final class DesktopMain {
    private DesktopMain() {}

    public static void main(String[] args) {
        String version = Objects.requireNonNullElse(DesktopMain.class.getPackage().getImplementationVersion(), "development");
        EventQueue.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (ReflectiveOperationException | javax.swing.UnsupportedLookAndFeelException ignored) {
                // Swing supplies a cross-platform look and feel.
            }
            new ArchiveWindow(version).setVisible(true);
        });
    }
}
