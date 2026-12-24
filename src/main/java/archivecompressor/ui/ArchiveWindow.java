package archivecompressor.ui;

import archivecompressor.engine.ArchivePaths;
import archivecompressor.engine.ArchivePlanner;
import archivecompressor.engine.CompressionSettings;
import archivecompressor.engine.CompletionSummary;
import archivecompressor.engine.CompressionSettings.VideoQuality;
import archivecompressor.engine.CopyJob;
import archivecompressor.engine.DestinationMode;
import archivecompressor.engine.JobControl;
import archivecompressor.engine.JobEvent;
import archivecompressor.engine.JobJournal;
import archivecompressor.engine.Parallelism;
import archivecompressor.engine.ReportDetails;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.DefaultTableModel;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.prefs.Preferences;

final class ArchiveWindow extends JFrame {
    private enum Phase { IDLE, ANALYZING, RUNNING, PAUSING, STOPPING }
    private record Active(JobEvent.Progress event, long started) {}

    private static final Color PAPER = new Color(0xf4f6fa);
    private static final Color INK = new Color(0x172b45);
    private static final Color MUTED = new Color(0x4d6076);
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final String AUTO = "Авто";
    private static final String LOSSLESS = "Без потерь";

    private final String version;
    private final Preferences preferences = Preferences.userNodeForPackage(ArchiveWindow.class);
    private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentLinkedQueue<JobEvent> events = new ConcurrentLinkedQueue<>();
    private final AtomicReference<ArchivePlanner.Scan> scanner = new AtomicReference<>();
    private final LinkedHashMap<Long, Active> active = new LinkedHashMap<>();
    private final Timer timer = new Timer(250, event -> refresh());
    private final JTextField input = new JTextField();
    private final JTextField output = new JTextField();
    private final JButton inputBrowse = new JButton("Обзор…");
    private final JButton outputBrowse = new JButton("Обзор…");
    private final JComboBox<String> images = new JComboBox<>(new String[]{"Качество JPEG", LOSSLESS});
    private final JSpinner quality = new JSpinner(new SpinnerNumberModel(80, 70, 100, 1));
    private final JCheckBox progressive = new JCheckBox("Прогрессивный", true);
    private final JCheckBox compressDocuments = new JCheckBox("Сжимать документы в ZIP",
            DesktopSettings.DEFAULT.compression().compressDocuments());
    private final JCheckBox verifyOutput = new JCheckBox("Проверить результирующий архив", true);
    private final JCheckBox includeHidden = new JCheckBox("Обрабатывать скрытые файлы", false);
    private final JCheckBox compressImages = new JCheckBox("Сжимать", true);
    private final JCheckBox video = new JCheckBox("Сжимать", true);
    private final JCheckBox fastVideo = new JCheckBox("Быстрый режим", true);
    private final JTextField jobs = new JTextField(AUTO, 5);
    private final JButton analyze = new JButton("Анализировать");
    private final JButton start = new JButton("Начать");
    private final JButton pause = new JButton("Пауза");
    private final JButton stop = new JButton("Остановить");
    private final JButton resume = new JButton("Продолжить");
    private final JButton report = new JButton("Открыть отчёт");
    private final JLabel notice = new JLabel();
    private final JLabel status = new JLabel("Укажите входную и выходную папки");
    private final JLabel counts = new JLabel(" ");
    private final JProgressBar overall = new JProgressBar();
    private final JTextArea history = new JTextArea(5, 65);
    private final DefaultTableModel rows = new DefaultTableModel(new String[]{"Относительный путь", "Этап", "Прогресс", "Время"}, 0) {
        @Override public boolean isCellEditable(int row, int column) { return false; }
    };
    private final JTable tasks = new JTable(rows);

    private Phase phase = Phase.IDLE;
    private DesktopSettings.Prepared plan;
    private JobControl.Saved saved;
    private CopyJob.Cancellation cancellation;
    private java.util.concurrent.atomic.AtomicBoolean analysisCancelled;
    private Path runOutput;
    private long started;
    private long stoppedAt;
    private long initialBytes;
    private long generation;
    private long nextPoll;
    private boolean reading;
    private boolean restoring;
    private boolean engineStarted;
    private boolean waitingForMemory;
    private boolean pausePending;
    private boolean closing;

    ArchiveWindow(String version) {
        super("ArchiveCompress");
        this.version = version;
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        setMinimumSize(new Dimension(710, 645));
        setContentPane(content());
        setupActions();
        restore(DesktopSettings.load(preferences));
        refreshControls();
        setSize(850, 740);
        setLocationRelativeTo(null);
        timer.start();
    }

    private JPanel content() {
        var root = new JPanel(new BorderLayout(0, 14));
        root.setBorder(BorderFactory.createEmptyBorder(18, 22, 18, 22));
        root.setBackground(PAPER);
        var controls = new JPanel(new GridBagLayout());
        controls.setOpaque(false);
        var title = new JLabel("Сжатие архива");
        title.setFont(title.getFont().deriveFont(Font.BOLD, 24f));
        title.setForeground(INK);
        place(controls, title, 0, 0, 3, 0, GridBagConstraints.HORIZONTAL);
        row(controls, "Входная папка", input, inputBrowse, 1);
        row(controls, "Выходная папка", output, outputBrowse, 2);
        compressDocuments.setOpaque(false);
        compressImages.setOpaque(false);
        video.setOpaque(false);
        fastVideo.setOpaque(false);
        compressDocuments.setToolTipText("Если снять флажок, документы и другие файлы вне категорий изображений и видео копируются без изменений");
        compressImages.setToolTipText("Если снять флажок, изображения копируются без изменений");
        video.setToolTipText("Если снять флажок, видео копируется без изменений");
        fastVideo.setToolTipText("Пропустить оценку VMAF и полную проверку видео. Проверить дорожки, длительность и размер.");
        row(controls, "Документы", compressDocuments, null, 3);
        var imagePanel = new JPanel(new FlowLayout(FlowLayout.LEADING, 0, 0));
        imagePanel.setOpaque(false);
        imagePanel.add(compressImages);
        imagePanel.add(Box.createHorizontalStrut(10));
        imagePanel.add(images);
        imagePanel.add(Box.createHorizontalStrut(10));
        imagePanel.add(quality);
        imagePanel.add(Box.createHorizontalStrut(10));
        progressive.setOpaque(false);
        progressive.setToolTipText("Сохранять JPEG в прогрессивном формате");
        imagePanel.add(progressive);
        row(controls, "Изображения", imagePanel, null, 4);
        var videoPanel = new JPanel(new FlowLayout(FlowLayout.LEADING, 0, 0));
        videoPanel.setOpaque(false);
        videoPanel.add(video);
        videoPanel.add(Box.createHorizontalStrut(12));
        videoPanel.add(fastVideo);
        videoPanel.add(Box.createHorizontalStrut(18));
        var jobsLabel = new JLabel("Параллельность ");
        jobsLabel.setLabelFor(jobs);
        videoPanel.add(jobsLabel);
        videoPanel.add(jobs);
        row(controls, "Видео", videoPanel, null, 5);
        notice.setForeground(MUTED);
        place(controls, notice, 0, 6, 3, 1, GridBagConstraints.HORIZONTAL);
        var commands = new JPanel(new FlowLayout(FlowLayout.LEADING, 8, 0));
        commands.setOpaque(false);
        for (var button : List.of(analyze, start, pause, stop, resume)) {
            commands.add(button);
        }
        place(controls, commands, 0, 7, 3, 1, GridBagConstraints.HORIZONTAL);
        root.add(controls, BorderLayout.NORTH);

        var results = new JPanel(new BorderLayout(0, 8));
        results.setOpaque(false);
        var progress = new JPanel();
        progress.setOpaque(false);
        progress.setLayout(new BoxLayout(progress, BoxLayout.Y_AXIS));
        status.setFont(status.getFont().deriveFont(Font.BOLD, 15f));
        status.setForeground(INK);
        counts.setForeground(MUTED);
        overall.setStringPainted(true);
        for (var component : List.of(status, counts, overall)) {
            component.setAlignmentX(LEFT_ALIGNMENT);
            progress.add(component);
            progress.add(Box.createVerticalStrut(5));
        }
        results.add(progress, BorderLayout.NORTH);

        tasks.setFillsViewportHeight(true);
        tasks.setRowHeight(23);
        tasks.getColumnModel().getColumn(0).setPreferredWidth(340);
        tasks.getColumnModel().getColumn(1).setPreferredWidth(175);
        tasks.getColumnModel().getColumn(2).setPreferredWidth(155);
        tasks.getColumnModel().getColumn(2).setCellRenderer(new TaskProgress());
        tasks.getColumnModel().getColumn(3).setPreferredWidth(60);
        history.setEditable(false);
        history.setFont(UIManager.getFont("Label.font").deriveFont(12f));
        history.setLineWrap(true);
        history.setWrapStyleWord(true);
        var split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, section("Активные задания", tasks), section("Журнал событий", history));
        split.setResizeWeight(.65);
        split.setBorder(null);
        results.add(split, BorderLayout.CENTER);
        var footer = new JPanel(new BorderLayout(8, 0));
        footer.setOpaque(false);
        var options = new JPanel(new FlowLayout(FlowLayout.LEADING, 8, 0));
        options.setOpaque(false);
        options.add(verifyOutput);
        options.add(includeHidden);
        footer.add(options, BorderLayout.LINE_START);
        footer.add(report, BorderLayout.LINE_END);
        results.add(footer, BorderLayout.SOUTH);
        root.add(results, BorderLayout.CENTER);
        return root;
    }

    private static JPanel section(String title, JComponent content) {
        var panel = new JPanel(new BorderLayout(0, 5));
        panel.setOpaque(false);
        var label = new JLabel(title);
        label.setForeground(INK);
        label.setFont(label.getFont().deriveFont(Font.BOLD));
        panel.add(label, BorderLayout.NORTH);
        panel.add(new JScrollPane(content), BorderLayout.CENTER);
        return panel;
    }

    private static void row(JPanel parent, String text, JComponent field, JButton extra, int row) {
        var label = new JLabel(text);
        label.setLabelFor(field);
        place(parent, label, 0, row, 1, 0, GridBagConstraints.NONE);
        place(parent, field, 1, row, extra == null ? 2 : 1, 1, GridBagConstraints.HORIZONTAL);
        if (extra != null) {
            place(parent, extra, 2, row, 1, 0, GridBagConstraints.NONE);
        }
    }

    private static void place(JPanel parent, Component component, int x, int y, int width, double weight, int fill) {
        var layout = new GridBagConstraints();
        layout.gridx = x;
        layout.gridy = y;
        layout.gridwidth = width;
        layout.weightx = weight;
        layout.fill = fill;
        layout.anchor = GridBagConstraints.LINE_START;
        layout.insets = new Insets(3, 0, y == 0 ? 9 : 3, 8);
        parent.add(component, layout);
    }

    private void setupActions() {
        watch(input, () -> changed(false));
        watch(output, () -> changed(true));
        watch(jobs, () -> changed(false));
        images.addActionListener(event -> changed(false));
        video.addActionListener(event -> changed(false));
        fastVideo.addActionListener(event -> changed(false));
        compressImages.addActionListener(event -> changed(false));
        compressDocuments.addActionListener(event -> changed(false));
        includeHidden.addActionListener(event -> changed(false));
        quality.addChangeListener(event -> changed(false));
        progressive.addActionListener(event -> changed(false));
        inputBrowse.addActionListener(event -> choose(input));
        outputBrowse.addActionListener(event -> choose(output));
        analyze.addActionListener(event -> analyze());
        start.addActionListener(event -> start(false));
        resume.addActionListener(event -> start(true));
        stop.addActionListener(event -> confirmStop());
        pause.addActionListener(event -> pause());
        report.addActionListener(event -> openReport());
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent event) { close(); }
        });
    }

    private static void watch(JTextField field, Runnable update) {
        field.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent event) { update.run(); }
            @Override public void removeUpdate(DocumentEvent event) { update.run(); }
            @Override public void changedUpdate(DocumentEvent event) { update.run(); }
        });
    }

    private void choose(JTextField field) {
        var chooser = new JFileChooser();
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setDialogTitle(field == input ? "Выберите входную папку" : "Выберите папку результата");
        boolean choosingOutput = field == output;
        var sourceFolder = choosingOutput ? new java.io.File(input.getText().strip()) : null;
        if (sourceFolder != null && !input.getText().isBlank() && sourceFolder.isDirectory()) {
            chooser.setCurrentDirectory(sourceFolder.getAbsoluteFile());
        } else if (!field.getText().isBlank()) {
            chooser.setSelectedFile(new java.io.File(field.getText().strip()));
        }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            Path selected = chooser.getSelectedFile().toPath();
            try {
                if (choosingOutput && !input.getText().isBlank()) {
                    ArchivePaths.resolve(DesktopSettings.path(input.getText()), selected);
                }
                field.setText(selected.toAbsolutePath().toString());
            } catch (IOException | IllegalArgumentException ex) {
                showError(ex);
            }
        }
    }

    private void changed(boolean destinationChanged) {
        if (restoring) {
            return;
        }
        plan = null;
        if (destinationChanged) {
            generation++;
            saved = null;
            started = 0;
            stoppedAt = 0;
            nextPoll = System.nanoTime() + 400_000_000;
        }
        if (saved == null) {
            status.setText("Постройте план для выбранных настроек");
            counts.setText(" ");
            overall.setValue(0);
        }
        refreshControls();
    }

    private DesktopSettings settings() {
        try {
            quality.commitEdit();
        } catch (java.text.ParseException ex) {
            throw new IllegalArgumentException("Качество JPEG должно быть от 70 до 100.", ex);
        }
        VideoQuality videoQuality = VideoQuality.ORIGINAL;
        if (video.isSelected()) {
            videoQuality = fastVideo.isSelected() ? VideoQuality.FAST : VideoQuality.HIGH;
        }
        return new DesktopSettings(input.getText(), output.getText(),
                new CompressionSettings(images.getSelectedIndex() == 1 ? OptionalInt.empty() : OptionalInt.of((int) quality.getValue()),
                        videoQuality, progressive.isSelected(),
                        compressImages.isSelected(), compressDocuments.isSelected()),
                DesktopSettings.parallelism(jobs.getText()));
    }

    private void analyze() {
        try {
            var chosen = settings();
            Path source = chosen.inputPath();
            Path destination = chosen.outputPath();
            boolean includeHiddenFiles = includeHidden.isSelected();
            remember(chosen);
            plan = null;
            generation++;
            phase = Phase.ANALYZING;
            var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
            analysisCancelled = cancelled;
            status.setText("Анализ архива");
            overall.setValue(0);
            overall.setIndeterminate(true);
            overall.setString("Сканирование");
            refreshControls();
            background(() -> {
                var paths = ArchivePaths.resolve(source, destination);
                JobControl.checkNewDestination(paths.output());
                return new ArchivePlanner().analyze(source, destination, chosen.jobs(), includeHiddenFiles, scanner::set, cancelled::get);
            }, result -> {
                if (cancelled.get()) {
                    analysisStopped();
                    return;
                }
                analysisCancelled = null;
                phase = Phase.IDLE;
                scanner.set(null);
                overall.setIndeterminate(false);
                overall.setString(null);
                plan = new DesktopSettings.Prepared(chosen, result);
                boolean fits = result.requiredBytes() <= result.usableBytes();
                status.setText(fits ? "План готов" : "Недостаточно места для плана");
                counts.setText(String.format("Файлов %d · Исключений %d · Исходный объём %s · Нужно %s · Свободно %s",
                        result.files().size(), result.issues().size(), size(result.sourceBytes()), size(result.requiredBytes()),
                        size(result.usableBytes())));
                log("Анализ завершён. " + counts.getText());
                refreshControls();
            }, error -> {
                if (cancelled.get()) analysisStopped();
                else { analysisCancelled = null; operationFailed(error); }
            });
        } catch (IllegalArgumentException ex) {
            showError(ex);
        }
    }

    private void start(boolean continuing) {
        try {
            var chosen = settings();
            var prepared = plan;
            if (!continuing && (prepared == null || !prepared.matches(chosen))) {
                changed(false);
                return;
            }
            Path destination = chosen.outputPath();
            DestinationMode mode = continuing ? DestinationMode.EMPTY : chooseDestinationMode(prepared.archive().paths().output());
            if (mode == null) {
                return;
            }
            remember(chosen);
            generation++;
            started = System.nanoTime();
            stoppedAt = 0;
            initialBytes = continuing && saved != null ? saved.snapshot().processedBytes() : 0;
            if (!continuing) {
                saved = null;
            }
            phase = Phase.RUNNING;
            engineStarted = false;
            waitingForMemory = false;
            runOutput = destination;
            plan = null;
            active.clear();
            events.clear();
            var token = new CopyJob.Cancellation();
            cancellation = token;
            status.setText(continuing ? "Восстановление задания" : "Подготовка задания");
            overall.setIndeterminate(true);
            refreshControls();
            var engine = new CopyJob(events::add, verifyOutput.isSelected());
            background(() -> continuing ? engine.resume(destination, Optional.of(chosen.jobs()), token)
                    : engine.start(prepared.archive(), chosen.compression(), chosen.jobs(), version, token, mode),
                    result -> finished(result), this::operationFailed);
        } catch (IllegalArgumentException | IOException ex) {
            showError(ex);
        }
    }

    private DestinationMode chooseDestinationMode(Path destination) throws IOException {
        if (!JobControl.destinationHasFiles(destination)) {
            return DestinationMode.EMPTY;
        }
        Object[] options = {"Очистить папку", "Заменить совпадающие файлы", "Отмена"};
        int answer = JOptionPane.showOptionDialog(this,
                "Выходная папка содержит файлы.\n" + destination
                        + "\n\nОчистка удалит всё содержимое папки. При замене совпадений остальные файлы сохранятся.",
                "Выходная папка не пуста", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE,
                null, options, options[2]);
        return switch (answer) {
            case 0 -> DestinationMode.CLEAR;
            case 1 -> DestinationMode.REPLACE_FILES;
            default -> null;
        };
    }

    private void pause() {
        boolean local = cancellation != null;
        Path destination = local ? runOutput : saved.snapshot().output();
        if (local) {
            phase = Phase.PAUSING;
        }
        pausePending = true;
        pause.setEnabled(false);
        status.setText("Ожидание паузы");
        background(() -> JobControl.pause(destination), result -> {
            pausePending = false;
            if (!local) {
                saved = new JobControl.Saved(result, false);
                display(result);
            }
            refreshControls();
        }, error -> {
            pausePending = false;
            if (phase == Phase.PAUSING) {
                phase = Phase.RUNNING;
            }
            showError(error);
            refreshControls();
        });
    }

    private void confirmStop() {
        if (analysisCancelled != null) {
            var current = analysisCancelled;
            if (JOptionPane.showConfirmDialog(this, "Остановить анализ?", "Остановка анализа",
                    JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE) == JOptionPane.YES_OPTION
                    && analysisCancelled == current) {
                stopAnalysis();
            }
            return;
        }
        if (cancellation != null && JOptionPane.showConfirmDialog(this,
                "Остановить обработку? Её можно будет продолжить позже.", "Остановка задания",
                JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE) == JOptionPane.YES_OPTION) {
            stop();
        }
    }

    private void stopAnalysis() {
        phase = Phase.STOPPING;
        status.setText("Анализ останавливается");
        analysisCancelled.set(true);
        refreshControls();
    }

    private void analysisStopped() {
        analysisCancelled = null;
        scanner.set(null);
        phase = Phase.IDLE;
        overall.setIndeterminate(false);
        overall.setString(null);
        status.setText("Анализ остановлен");
        log("Анализ остановлен.");
        if (closing) disposeWindow();
        else refreshControls();
    }

    private void stop() {
        if (cancellation != null) {
            phase = Phase.STOPPING;
            status.setText("Останавливается");
            cancellation.stop();
            refreshControls();
        }
    }

    private void finished(JobJournal.Snapshot result) {
        flushEvents();
        generation++;
        stoppedAt = System.nanoTime();
        phase = Phase.IDLE;
        cancellation = null;
        runOutput = null;
        active.clear();
        saved = new JobControl.Saved(result, false);
        display(result);
        log(status.getText() + ". " + counts.getText());
        refreshControls();
        if (closing) {
            disposeWindow();
        } else if (result.state().startsWith("completed")) {
            background(() -> CompletionSummary.read(result),
                    summary -> showCompletionSummary(result, summary), this::operationFailed);
        }
    }

    private void showCompletionSummary(JobJournal.Snapshot result, CompletionSummary summary) {
        var text = new StringBuilder();
        text.append("Время последнего запуска: ").append(elapsed(stoppedAt - started))
                .append("\nИсходный размер: ").append(size(result.sourceBytes()))
                .append("\nРазмер результата: ").append(size(result.resultBytes()));
        for (var entry : List.of(
                Map.entry(CompletionSummary.Kind.PHOTOS, "Фото"),
                Map.entry(CompletionSummary.Kind.DOCUMENTS, "Документы"),
                Map.entry(CompletionSummary.Kind.VIDEOS, "Видео"))) {
            var count = summary.counts().get(entry.getKey());
            if (count != null) {
                text.append("\n").append(entry.getValue()).append(" — обработано: ")
                        .append(count.processed()).append(", скопировано без сжатия: ").append(count.copied());
                if (count.failed() > 0) {
                    text.append(", не удалось обработать: ").append(count.failed());
                }
            }
        }
        var content = new JPanel(new BorderLayout(0, 10));
        var overview = new JTextArea(text.toString());
        overview.setEditable(false);
        overview.setOpaque(false);
        overview.setFont(UIManager.getFont("Label.font"));
        content.add(overview, BorderLayout.NORTH);
        if (result.errors() + result.issues() > 0 || !summary.largeFiles().isEmpty()) {
            var problems = new JPanel(new BorderLayout(0, 5));
            problems.add(new JLabel("Ошибки, исключения и предупреждения"), BorderLayout.NORTH);
            var details = new JTextPane();
            details.setEditable(false);
            details.setFont(UIManager.getFont("Label.font"));
            var document = details.getStyledDocument();
            var regular = new javax.swing.text.SimpleAttributeSet();
            var bold = new javax.swing.text.SimpleAttributeSet();
            javax.swing.text.StyleConstants.setBold(bold, true);
            try {
                for (String issue : summary.issues()) {
                    document.insertString(document.getLength(), issue + "\n\n", regular);
                }
                for (String warning : summary.largeFiles()) {
                    document.insertString(document.getLength(), warning + "\n\n", bold);
                }
            } catch (javax.swing.text.BadLocationException ex) {
                throw new IllegalStateException(ex);
            }
            details.setCaretPosition(0);
            problems.add(new JScrollPane(details), BorderLayout.CENTER);
            problems.add(new JLabel("Подробности находятся в отчёте."), BorderLayout.SOUTH);
            content.add(problems, BorderLayout.CENTER);
        }
        var close = new JButton("OK");
        var buttons = new JPanel(new FlowLayout(FlowLayout.CENTER));
        buttons.add(close);
        content.add(buttons, BorderLayout.SOUTH);
        var dialog = new JDialog(this, "Результат сжатия", true);
        close.addActionListener(event -> dialog.dispose());
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        dialog.setContentPane(content);
        dialog.setSize(700, 460);
        dialog.setResizable(false);
        dialog.setLocationRelativeTo(this);
        dialog.setVisible(true);
    }

    private void operationFailed(Exception error) {
        generation++;
        phase = Phase.IDLE;
        cancellation = null;
        runOutput = null;
        active.clear();
        events.clear();
        overall.setIndeterminate(false);
        overall.setString(null);
        scanner.set(null);
        status.setText("Операция завершилась с ошибкой");
        if (closing) {
            disposeWindow();
        } else {
            showError(error);
            refreshControls();
        }
    }

    private void refresh() {
        flushEvents();
        if (phase == Phase.ANALYZING) {
            var scan = scanner.get();
            if (scan != null) {
                counts.setText("Папка " + (scan.folder() == null ? "." : scan.folder()) + " · Файлов " + scan.files() + " · " + size(scan.bytes()));
            }
        } else {
            poll();
        }
    }

    private void poll() {
        long now = System.nanoTime();
        if (reading || now < nextPoll || output.getText().isBlank() || phase == Phase.IDLE && plan != null) {
            return;
        }
        Path destination;
        try {
            destination = runOutput != null ? runOutput : DesktopSettings.path(output.getText());
        } catch (IllegalArgumentException ex) {
            return;
        }
        long current = generation;
        boolean activeOnly = phase != Phase.IDLE || saved != null && saved.completed();
        reading = true;
        nextPoll = now + 500_000_000;
        background(() -> activeOnly ? JobControl.findActive(destination) : JobControl.find(destination), result -> {
            reading = false;
            if (generation == current && result.isPresent()) {
                var previous = saved;
                saved = result.orElseThrow();
                var snapshot = saved.snapshot();
                if (previous == null || !previous.snapshot().jobId().equals(snapshot.jobId())) {
                    if (phase == Phase.IDLE && !saved.completed()) {
                        restore(DesktopSettings.restore(snapshot));
                    }
                }
                display(snapshot);
                refreshControls();
            } else if (generation == current && phase == Phase.IDLE && saved != null && !saved.completed()) {
                saved = null;
                changed(false);
            }
        }, ignored -> reading = false);
    }

    private void flushEvents() {
        for (JobEvent event; (event = events.poll()) != null; ) {
            switch (event) {
                case JobEvent.PlanReady ready -> log("В журнале " + ready.files() + " файлов · " + size(ready.sourceBytes()));
                case JobEvent.Started running -> {
                    engineStarted = true;
                    log("Обработка началась");
                    refreshControls();
                }
                case JobEvent.Progress progress -> {
                    waitingForMemory = false;
                    active.compute(progress.taskId(), (id, was) ->
                            new Active(progress, was == null ? System.nanoTime() : was.started()));
                }
                case JobEvent.Finished completed -> {
                    active.remove(completed.taskId());
                    if (completed.outcome().equals("failed")) {
                        log("Ошибка · " + completed.relativePath() + " · " + completed.errorCode());
                    } else if (completed.outcome().equals("fallback")) {
                        log("Копирование документов · " + completed.relativePath() + " · " + completed.errorCode());
                    }
                }
                case JobEvent.Pausing waiting -> log("Ожидание завершения активных заданий");
                case JobEvent.WaitingForMemory waiting -> {
                    waitingForMemory = true;
                    log("Ожидание свободной памяти для обработки изображения");
                }
            }
        }
        if (rows.getRowCount() != active.size()) {
            rows.setRowCount(active.size());
        }
        int row = 0;
        long now = System.nanoTime();
        for (var entry : active.values()) {
            var event = entry.event();
            Object[] cells = {event.relativePath(), stage(event.stage()), event, elapsed(now - entry.started())};
            for (int column = 0; column < cells.length; column++) {
                if (!Objects.equals(rows.getValueAt(row, column), cells[column])) {
                    rows.setValueAt(cells[column], row, column);
                }
            }
            row++;
        }
    }

    private static String stage(String stage) {
        return switch (stage) {
            case "checking_source" -> "Чтение и проверка";
            case "copying" -> "Копирование";
            case "retry_wait" -> "Ожидание повторной попытки";
            case "checking_result" -> "Проверка копии";
            case "rechecking_source" -> "Проверка исходника";
            case "checking_zip_sources" -> "Чтение документов";
            case "packing_zip" -> "Создание ZIP";
            case "checking_zip" -> "Проверка ZIP";
            case "jpeg_prepare" -> "Подготовка JPEG";
            case "jp2_convert" -> "Преобразование JPEG 2000";
            case "video_probe" -> "Проверка дорожек и кадров";
            case "video_verify" -> "Проверка результата и VMAF";
            case "video_verify_structure" -> "Проверка дорожек и длительности";
            case "jpeg_verify_output" -> "Проверка JPEG перед записью";
            case "image_prepare_lossless" -> "Подготовка изображения";
            case "jpeg_encode_lossless" -> "JPEG без потерь";
            case "png_encode_lossless" -> "Сжатие PNG";
            case "image_verify_pixels" -> "Сверка пикселей";
            case "verified" -> "Публикация";
            default -> {
                if (stage.startsWith("jpeg_encode_")) {
                    yield "Jpegli · качество " + stage.substring("jpeg_encode_".length());
                }
                if (stage.startsWith("jpeg_quality_")) {
                    yield "Проверка качества · " + stage.substring("jpeg_quality_".length());
                }
                if (stage.startsWith("video_full_")) {
                    yield "Кодирование всего видео · CRF " + stage.substring("video_full_".length());
                }
                yield stage;
            }
        };
    }

    private static final class TaskProgress extends JProgressBar implements javax.swing.table.TableCellRenderer {
        private TaskProgress() {
            setStringPainted(true);
        }

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean selected, boolean focused,
                                                       int row, int column) {
            var progress = (JobEvent.Progress) value;
            boolean unknown = progress.bytes() < 0 && progress.percent() == 0;
            setIndeterminate(unknown);
            setValue(progress.percent());
            setString(unknown ? "В работе" : progress.bytes() < 0 ? progress.percent() + "%"
                    : ArchiveWindow.size(progress.bytes()) + " / " + ArchiveWindow.size(progress.totalBytes()));
            setToolTipText(unknown ? "Длительная операция" : progress.percent() + "%");
            return this;
        }
    }

    private void display(JobJournal.Snapshot snapshot) {
        String title = switch (phase) {
            case PAUSING -> "Ожидание паузы";
            case STOPPING -> "Останавливается";
            default -> switch (snapshot.state()) {
                case "completed" -> "Готово";
                case "completed_with_exceptions" -> "Готово с исключениями";
                case "paused" -> "Пауза подтверждена";
                case "stopped" -> "Остановлено";
                case "running", "pausing" -> saved.writerActive()
                        ? pausePending || snapshot.pauseRequested() || snapshot.state().equals("pausing")
                            ? "Ожидание паузы"
                            : phase == Phase.RUNNING && waitingForMemory ? "Ожидание свободной памяти" : "Обработка архива"
                        : "Прерванное задание";
                default -> "Сохранённое задание";
            };
        };
        status.setText(title);
        int percent = DesktopSettings.progress(snapshot.processedBytes(), snapshot.sourceBytes());
        if (snapshot.state().equals("completed") && snapshot.sourceBytes() == 0) {
            percent = 100;
        }
        overall.setIndeterminate(false);
        overall.setString(null);
        overall.setValue(percent);
        int done = snapshot.copied() + snapshot.archived() + snapshot.optimized();
        if (snapshot.state().startsWith("completed")) {
            counts.setText(String.format("Файлов %d из %d · Исключений %d · %s → %s · Экономия %s",
                    done, snapshot.files(), snapshot.errors() + snapshot.issues(), size(snapshot.processedBytes()),
                    size(snapshot.resultBytes()), size(snapshot.processedBytes() - snapshot.resultBytes())));
        } else {
            long runtime = started == 0 ? 0 : (stoppedAt == 0 ? System.nanoTime() : stoppedAt) - started;
            String duration = started == 0 ? "" : " · Прошло " + elapsed(runtime);
            if (phase == Phase.RUNNING && !snapshot.pauseRequested()) {
                var estimate = snapshot.archived() == 0 && snapshot.optimized() == 0 && snapshot.copied() >= 2
                        ? DesktopSettings.estimateSeconds(snapshot.sourceBytes() - snapshot.processedBytes(),
                                snapshot.processedBytes() - initialBytes, runtime)
                        : java.util.OptionalLong.empty();
                if (estimate.isPresent()) {
                    duration += " · Осталось ≈ " + elapsed(estimate.getAsLong() * 1_000_000_000L);
                }
            }
            int activeJobs = saved.writerActive() ? snapshot.active() : 0;
            int queuedJobs = snapshot.queued() + snapshot.active() - activeJobs;
            counts.setText(String.format("Файлов %d из %d · Активных %d · В очереди %d · Исключений %d%s",
                    done, snapshot.files(), activeJobs, queuedJobs, snapshot.errors() + snapshot.issues(), duration));
        }
    }

    private void refreshControls() {
        boolean idle = phase == Phase.IDLE;
        boolean external = idle && saved != null && saved.writerActive();
        boolean editable = idle && !external;
        boolean unfinished = saved != null && !saved.completed();
        for (var component : List.of(output, outputBrowse, jobs)) {
            component.setEnabled(editable);
        }
        for (var component : List.of(input, inputBrowse, compressImages, compressDocuments, video)) {
            component.setEnabled(editable && !unfinished);
        }
        boolean editImages = editable && !unfinished && compressImages.isSelected();
        fastVideo.setEnabled(editable && !unfinished && video.isSelected());
        images.setEnabled(editImages);
        quality.setEnabled(editImages && images.getSelectedIndex() == 0);
        progressive.setEnabled(editImages);
        notice.setText(compressImages.isSelected() && images.getSelectedIndex() == 0
                ? "JPEG кодируется с выбранным качеством." : " ");
        analyze.setEnabled(editable && !unfinished && !input.getText().isBlank() && !output.getText().isBlank());
        start.setEnabled(editable && !unfinished && plan != null);
        boolean waitingForPause = pausePending || saved != null && saved.writerActive() && saved.snapshot().pauseRequested();
        pause.setEnabled(!waitingForPause && (external || phase == Phase.RUNNING && engineStarted));
        stop.setEnabled(phase == Phase.ANALYZING || phase == Phase.RUNNING || phase == Phase.PAUSING);
        resume.setEnabled(editable && unfinished);
        report.setEnabled(saved != null && saved.snapshot().report().isPresent());
        verifyOutput.setEnabled(editable);
        includeHidden.setEnabled(editable && !unfinished);
    }

    private void openReport() {
        if (saved != null) {
            var snapshot = saved.snapshot();
            if (snapshot.report().isPresent()) {
                background(() -> ReportDetails.read(snapshot),
                        details -> showReport(snapshot, details), this::showError);
            }
        }
    }

    private void showReport(JobJournal.Snapshot snapshot, ReportDetails details) {
        var dialog = new JDialog(this, "Отчёт о сжатии", Dialog.ModalityType.MODELESS);
        var overview = new JTextArea();
        overview.setEditable(false);
        overview.setOpaque(false);
        overview.setFont(UIManager.getFont("Label.font"));
        var text = new StringBuilder("Исходный размер: ").append(size(snapshot.sourceBytes()))
                .append("    Размер результата: ").append(size(snapshot.resultBytes()))
                .append("\nФайлов: ").append(snapshot.files())
                .append("    Ошибок и исключений: ").append(snapshot.errors() + snapshot.issues());
        for (var entry : List.of(Map.entry(CompletionSummary.Kind.PHOTOS, "Фото"),
                Map.entry(CompletionSummary.Kind.DOCUMENTS, "Документы"),
                Map.entry(CompletionSummary.Kind.VIDEOS, "Видео"))) {
            var count = details.summary().counts().get(entry.getKey());
            if (count != null) {
                text.append("\n").append(entry.getValue()).append(" — обработано: ").append(count.processed())
                        .append(", скопировано без сжатия: ").append(count.copied());
                if (count.failed() > 0) text.append(", не завершено: ").append(count.failed());
            }
        }
        overview.setText(text.toString());
        var model = new DefaultTableModel(new String[]{"Исходный файл", "Результат", "Действие"}, 0) {
            @Override public boolean isCellEditable(int row, int column) { return false; }
        };
        for (var entry : details.entries()) {
            model.addRow(new Object[]{entry.source(), entry.destination(), entry.action()});
        }
        for (var issue : details.summary().issues()) {
            model.addRow(new Object[]{"", "", "Замечание: " + issue});
        }
        for (var largeFile : details.summary().largeFiles()) {
            model.addRow(new Object[]{"", "", "Большой файл: " + largeFile});
        }
        var table = new JTable(model) {
            @Override public String getToolTipText(java.awt.event.MouseEvent event) {
                int row = rowAtPoint(event.getPoint());
                int column = columnAtPoint(event.getPoint());
                return row < 0 || column < 0 ? null : String.valueOf(getValueAt(row, column));
            }
        };
        table.setAutoResizeMode(JTable.AUTO_RESIZE_OFF);
        table.getColumnModel().getColumn(0).setPreferredWidth(400);
        table.getColumnModel().getColumn(1).setPreferredWidth(400);
        table.getColumnModel().getColumn(2).setPreferredWidth(240);
        var buttons = new JPanel(new FlowLayout(FlowLayout.TRAILING));
        var export = new JButton("Экспортировать CSV");
        export.addActionListener(event -> exportReport(dialog, snapshot));
        var close = new JButton("Закрыть");
        close.addActionListener(event -> dialog.dispose());
        buttons.add(export);
        buttons.add(close);
        var content = new JPanel(new BorderLayout(8, 8));
        content.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        content.add(overview, BorderLayout.NORTH);
        content.add(new JScrollPane(table), BorderLayout.CENTER);
        content.add(buttons, BorderLayout.SOUTH);
        dialog.setContentPane(content);
        var screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        dialog.setSize(Math.min(1000, screen.width - 40), Math.min(620, screen.height - 40));
        dialog.setLocationRelativeTo(this);
        dialog.setVisible(true);
    }

    private void exportReport(JDialog dialog, JobJournal.Snapshot snapshot) {
        var chooser = new JFileChooser();
        chooser.setDialogTitle("Экспорт отчёта CSV");
        chooser.setSelectedFile(new java.io.File("отчёт.csv"));
        if (chooser.showSaveDialog(dialog) != JFileChooser.APPROVE_OPTION) return;
        Path target;
        try {
            target = chooser.getSelectedFile().toPath().toAbsolutePath().normalize();
        } catch (java.nio.file.InvalidPathException exception) {
            JOptionPane.showMessageDialog(dialog, "Проверьте имя и путь файла отчёта.", "Экспорт отчёта",
                    JOptionPane.ERROR_MESSAGE);
            return;
        }
        if (!target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv")) {
            target = target.resolveSibling(target.getFileName() + ".csv");
        }
        if (Files.exists(target) && JOptionPane.showConfirmDialog(dialog,
                "Файл уже существует. Заменить его?", "Экспорт отчёта",
                JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.YES_OPTION) return;
        Path destination = target;
        background(() -> {
            Files.copy(snapshot.report().orElseThrow(), destination, StandardCopyOption.REPLACE_EXISTING);
            return null;
        }, ignored -> JOptionPane.showMessageDialog(dialog, "Отчёт сохранён.", "Экспорт отчёта",
                JOptionPane.INFORMATION_MESSAGE), this::showError);
    }

    private void restore(DesktopSettings settings) {
        restoring = true;
        try {
            input.setText(settings.input());
            output.setText(settings.output());
            images.setSelectedIndex(settings.compression().jpegQuality().isPresent() ? 0 : 1);
            quality.setValue(settings.compression().jpegQuality().orElse(80));
            progressive.setSelected(settings.compression().jpegProgressive());
            video.setSelected(settings.compression().videoQuality() != VideoQuality.ORIGINAL);
            fastVideo.setSelected(video.isSelected()
                    ? settings.compression().videoQuality() == VideoQuality.FAST
                    : preferences.getBoolean("fastVideo", true));
            compressImages.setSelected(settings.compression().compressImages());
            compressDocuments.setSelected(settings.compression().compressDocuments());
            jobs.setText(settings.jobs().limit().isPresent() ? Integer.toString(settings.jobs().limit().getAsInt()) : AUTO);
        } finally {
            restoring = false;
        }
    }

    private void remember(DesktopSettings settings) {
        try {
            preferences.putInt("jpeg", settings.compression().jpegQuality().orElse(0));
            preferences.putBoolean("jpegProgressive", settings.compression().jpegProgressive());
            preferences.putBoolean("compressImages", settings.compression().compressImages());
            preferences.putBoolean("compressDocuments", settings.compression().compressDocuments());
            preferences.put("video", settings.compression().videoQuality().name());
            preferences.putBoolean("fastVideo", fastVideo.isSelected());
            preferences.put("jobs", settings.jobs().limit().isPresent() ? Integer.toString(settings.jobs().limit().getAsInt()) : AUTO);
        } catch (IllegalArgumentException | SecurityException ex) {
            log("Не удалось сохранить предпочтения.");
        }
    }

    private void close() {
        if (analysisCancelled != null) {
            var current = analysisCancelled;
            if (phase != Phase.STOPPING && JOptionPane.showConfirmDialog(this,
                    "Остановить анализ и закрыть окно?", "Анализ выполняется",
                    JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) {
                if (analysisCancelled == current) {
                    closing = true;
                    stopAnalysis();
                } else {
                    disposeWindow();
                }
            }
        } else if (cancellation != null) {
            if (JOptionPane.showConfirmDialog(this, "Остановить задание и закрыть окно?", "Задание выполняется",
                    JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) {
                if (cancellation != null) {
                    closing = true;
                    stop();
                } else {
                    disposeWindow();
                }
            }
        } else {
            try {
                remember(settings());
            } catch (IllegalArgumentException ignored) {
                // Keep the most recent valid preferences.
            }
            disposeWindow();
        }
    }

    private void disposeWindow() {
        timer.stop();
        workers.shutdown();
        dispose();
    }

    private void showError(Exception error) {
        String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        log("Ошибка · " + message);
        JOptionPane.showMessageDialog(this, message, "ArchiveCompress", JOptionPane.ERROR_MESSAGE);
    }

    private void log(String message) {
        history.append(LocalTime.now().format(CLOCK) + "  " + message + System.lineSeparator());
        if (history.getLineCount() > 160) {
            try {
                history.replaceRange("", 0, history.getLineStartOffset(40));
            } catch (javax.swing.text.BadLocationException ex) {
                throw new IllegalStateException(ex);
            }
        }
        history.setCaretPosition(history.getDocument().getLength());
    }

    private static String size(long bytes) {
        return bytes < 1024 * 1024 ? String.format("%.1f КиБ", bytes / 1024.0)
                : bytes < 1024L * 1024 * 1024 ? String.format("%.1f МиБ", bytes / (1024.0 * 1024))
                : String.format("%.2f ГиБ", bytes / (1024.0 * 1024 * 1024));
    }

    private static String elapsed(long nanos) {
        var time = Duration.ofNanos(nanos);
        return String.format(Locale.ROOT, "%02d:%02d:%02d", time.toHours(), time.toMinutesPart(), time.toSecondsPart());
    }

    private <T> void background(java.util.concurrent.Callable<T> operation, Consumer<T> success, Consumer<Exception> failure) {
        workers.submit(() -> {
            try {
                T result = operation.call();
                EventQueue.invokeLater(() -> { if (isDisplayable()) success.accept(result); });
            } catch (Exception ex) {
                EventQueue.invokeLater(() -> { if (isDisplayable()) failure.accept(ex); });
            } catch (LinkageError ex) {
                var error = new IllegalStateException("Не удалось загрузить компоненты приложения. Перезапустите программу.", ex);
                EventQueue.invokeLater(() -> { if (isDisplayable()) failure.accept(error); });
            }
        });
    }
}
