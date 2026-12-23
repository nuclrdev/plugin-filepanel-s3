package dev.nuclr.plugin.core.panel.s3.share;

import static dev.nuclr.plugin.core.panel.s3.Messages.tr;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.datatransfer.StringSelection;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;

import dev.nuclr.plugin.core.panel.s3.S3Clients;
import dev.nuclr.plugin.core.panel.s3.S3Error;
import dev.nuclr.plugin.core.panel.s3.api.S3BucketEntry;
import dev.nuclr.plugin.core.panel.s3.auth.S3Profile;

/**
 * Share files to S3: pick a connection, a bucket, a folder and how long the links last; the
 * files are uploaded and the links put on the clipboard. Escape closes it at any point and
 * stops an upload under way.
 */
public final class S3ShareDialog {

	private static final int TEXT_WIDTH = 380;
	/** The last choices, so a second share starts where the first one went. */
	private static final Map<String, String> LAST_BUCKET = new ConcurrentHashMap<>();
	private static volatile String lastProfile;
	private static volatile S3Share.Expiry lastExpiry = S3Share.Expiry.DAY;

	private final JDialog dialog;
	private final List<S3Share.Item> items;
	private final List<S3Profile> profiles;
	private final AtomicBoolean cancelled = new AtomicBoolean();

	private S3ShareDialog(Window owner, List<S3Share.Item> items, List<S3Profile> profiles) {
		this.items = items;
		this.profiles = profiles;
		dialog = new JDialog(owner, tr("share.title"), java.awt.Dialog.ModalityType.MODELESS);
		dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
		var root = dialog.getRootPane();
		root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "close");
		root.getActionMap().put("close", new AbstractAction() {
			private static final long serialVersionUID = 1L;

			@Override
			public void actionPerformed(ActionEvent e) {
				dialog.dispose();
			}
		});
		dialog.addWindowListener(new WindowAdapter() {
			@Override
			public void windowClosed(WindowEvent e) {
				cancelled.set(true);
			}
		});
	}

	/**
	 * Open it over a window. Call on the event thread.
	 *
	 * @return the dialog, for tests and screenshots
	 */
	public static JDialog show(Component over, List<S3Share.Item> items, List<S3Profile> profiles) {
		Window owner = over instanceof Window w ? w : over == null ? null : SwingUtilities.getWindowAncestor(over);
		var share = new S3ShareDialog(owner, items, profiles);
		share.showForm();
		share.dialog.setLocationRelativeTo(owner);
		share.dialog.setVisible(true);
		return share.dialog;
	}

	private void showForm() {
		var form = form();
		var at = at();
		long bytes = items.stream().mapToLong(item -> Math.max(0, item.size())).sum();
		form.add(text(tr("share.summary", items.size(), size(bytes))), span(at));

		var profile = new JComboBox<S3Profile>(profiles.toArray(S3Profile[]::new));
		profile.setRenderer(new javax.swing.DefaultListCellRenderer() {
			private static final long serialVersionUID = 1L;

			@Override
			public Component getListCellRendererComponent(javax.swing.JList<?> list, Object value, int index,
					boolean selected, boolean focused) {
				return super.getListCellRendererComponent(list,
						value instanceof S3Profile p ? p.displayName() : value, index, selected, focused);
			}
		});
		for (var p : profiles) {
			if (p.getId().equals(lastProfile)) {
				profile.setSelectedItem(p);
			}
		}
		var bucket = new JComboBox<String>();
		bucket.setEditable(true);
		var bucketNote = new JLabel(" ");
		bucketNote.setForeground(dim());
		var folder = new JTextField(28);
		var expiry = new JComboBox<S3Share.Expiry>(S3Share.Expiry.values());
		expiry.setRenderer(new javax.swing.DefaultListCellRenderer() {
			private static final long serialVersionUID = 1L;

			@Override
			public Component getListCellRendererComponent(javax.swing.JList<?> list, Object value, int index,
					boolean selected, boolean focused) {
				return super.getListCellRendererComponent(list,
						value instanceof S3Share.Expiry e ? e.label() : value, index, selected, focused);
			}
		});
		expiry.setSelectedItem(lastExpiry);

		Runnable picked = () -> {
			var p = (S3Profile) profile.getSelectedItem();
			if (p == null) {
				return;
			}
			folder.setText(S3Share.folder(p, Instant.now()));
			fillBuckets(p, bucket, bucketNote);
		};
		profile.addActionListener(e -> picked.run());

		row(form, at, tr("share.profile"), profile);
		row(form, at, tr("share.bucket"), bucket);
		at.gridy++;
		at.gridx = 1;
		form.add(bucketNote, at);
		row(form, at, tr("share.folder"), folder);
		row(form, at, tr("share.expiry"), expiry);
		at.gridy++;
		at.gridx = 0;
		at.insets = new Insets(10, 4, 4, 4);
		form.add(note(tr("share.note"), dim()), span(at));

		var share = button(tr("share.button"), () -> {
			var p = (S3Profile) profile.getSelectedItem();
			Object b = bucket.getEditor().getItem();
			String chosen = b == null ? "" : b.toString().trim();
			if (p == null || chosen.isEmpty()) {
				bucketNote.setText(tr("share.bucket.needed"));
				bucketNote.setForeground(warning());
				return;
			}
			var e = (S3Share.Expiry) expiry.getSelectedItem();
			lastProfile = p.getId();
			LAST_BUCKET.put(p.getId(), chosen);
			lastExpiry = e;
			upload(p, chosen, S3Share.normaliseFolder(folder.getText()), e);
		});
		lay(form, share, button(tr("common.cancel"), dialog::dispose));
		dialog.getRootPane().setDefaultButton(share);
		picked.run();
	}

	private void fillBuckets(S3Profile profile, JComboBox<String> bucket, JLabel note) {
		String last = LAST_BUCKET.get(profile.getId());
		if (profile.isBucketScoped()) {
			bucket.setModel(new DefaultComboBoxModel<>(new String[] { profile.getBucket() }));
			bucket.setEnabled(false);
			note.setText(" ");
			return;
		}
		bucket.setEnabled(true);
		bucket.setModel(new DefaultComboBoxModel<>());
		bucket.getEditor().setItem(last == null ? "" : last);
		note.setForeground(dim());
		note.setText(tr("share.bucket.loading"));
		Thread.ofVirtual().name("s3-share-buckets").start(() -> {
			var listed = S3Clients.get(profile).listBuckets();
			SwingUtilities.invokeLater(() -> {
				if (cancelled.get()) {
					return;
				}
				if (!listed.isOk()) {
					// Credentials may write a bucket without listing them all; typing its name still works.
					note.setText(tr("share.bucket.type"));
					return;
				}
				var names = new ArrayList<String>();
				for (S3BucketEntry entry : listed.orNull()) {
					names.add(entry.name());
				}
				Object typed = bucket.getEditor().getItem();
				bucket.setModel(new DefaultComboBoxModel<>(names.toArray(String[]::new)));
				String keep = typed != null && !typed.toString().isBlank() ? typed.toString()
						: names.isEmpty() ? "" : names.get(0);
				bucket.setSelectedItem(keep);
				note.setText(names.isEmpty() ? tr("share.bucket.type") : " ");
			});
		});
	}

	private void upload(S3Profile profile, String bucket, String folder, S3Share.Expiry expiry) {
		var form = form();
		var at = at();
		var label = text(tr("share.uploading", items.size(), bucket));
		var bar = new JProgressBar(0, 1000);
		bar.setIndeterminate(true);
		form.add(label, span(at));
		at.gridy++;
		at.fill = GridBagConstraints.HORIZONTAL;
		form.add(bar, span(at));
		lay(form, button(tr("common.cancel"), dialog::dispose));
		Thread.ofVirtual().name("s3-share").start(() -> {
			var result = S3Share.share(S3Clients.get(profile), bucket, folder, items, expiry.duration(),
					(name, done, total) -> SwingUtilities.invokeLater(() -> {
						label.setText(html(tr("share.uploading.file", name)));
						if (total > 0) {
							bar.setIndeterminate(false);
							bar.setValue((int) Math.min(1000, done * 1000 / total));
						}
					}), cancelled::get);
			SwingUtilities.invokeLater(() -> {
				if (cancelled.get()) {
					return;
				}
				if (result.isOk()) {
					done(result.orNull(), expiry);
				} else {
					failed(result instanceof dev.nuclr.plugin.core.panel.s3.api.S3Result.Err<?> err ? err.error() : null);
				}
			});
		});
	}

	private void done(S3Share.Shared shared, S3Share.Expiry expiry) {
		boolean copied = copy(shared.text());
		var form = form();
		var at = at();
		form.add(text(copied ? tr("share.done.copied", shared.links().size(), expiry.label())
				: tr("share.done", shared.links().size(), expiry.label())), span(at));
		at.gridy++;
		at.fill = GridBagConstraints.BOTH;
		var links = new JTextArea(shared.text(), Math.min(6, Math.max(2, shared.links().size())), 50);
		links.setEditable(false);
		links.setLineWrap(false);
		form.add(new JScrollPane(links), span(at));
		if (shared.credentialsExpire() != null) {
			at.gridy++;
			at.fill = GridBagConstraints.NONE;
			String when = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
					.withLocale(dev.nuclr.plugin.core.panel.s3.Messages.locale())
					.format(shared.credentialsExpire().atZone(ZoneId.systemDefault()));
			form.add(note(tr("share.done.temporary", when), warning()), span(at));
		}
		var close = button(tr("share.close"), dialog::dispose);
		lay(form, button(tr("share.copy"), () -> copy(shared.text())), close);
		dialog.getRootPane().setDefaultButton(close);
	}

	private void failed(S3Error error) {
		var form = form();
		var at = at();
		form.add(note(tr("share.failed", error == null ? "" : error.display()), warning()), span(at));
		var close = button(tr("share.close"), dialog::dispose);
		lay(form, close);
		dialog.getRootPane().setDefaultButton(close);
	}

	private static boolean copy(String text) {
		try {
			Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
			return true;
		} catch (RuntimeException e) {
			return false;
		}
	}

	static String size(long bytes) {
		if (bytes < 1024) {
			return bytes + " B";
		}
		if (bytes < 1024 * 1024) {
			return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
		}
		if (bytes < 1024L * 1024 * 1024) {
			return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
		}
		return String.format(java.util.Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024 * 1024));
	}

	private static void row(JPanel form, GridBagConstraints at, String label, JComponent field) {
		at.gridy++;
		at.gridx = 0;
		at.gridwidth = 1;
		at.weightx = 0;
		at.fill = GridBagConstraints.NONE;
		at.insets = new Insets(4, 4, 4, 8);
		form.add(new JLabel(label), at);
		at.gridx = 1;
		at.weightx = 1;
		at.fill = GridBagConstraints.HORIZONTAL;
		at.insets = new Insets(4, 4, 4, 4);
		form.add(field, at);
	}

	private static GridBagConstraints span(GridBagConstraints at) {
		at.gridx = 0;
		at.gridwidth = 2;
		at.weightx = 1;
		return at;
	}

	private static JPanel form() {
		var form = new JPanel(new GridBagLayout());
		form.setBorder(BorderFactory.createEmptyBorder(14, 14, 6, 14));
		return form;
	}

	private static GridBagConstraints at() {
		var at = new GridBagConstraints();
		at.insets = new Insets(4, 4, 4, 4);
		at.anchor = GridBagConstraints.WEST;
		at.gridx = 0;
		at.gridy = 0;
		at.weightx = 1;
		return at;
	}

	private static String html(String plain) {
		return "<html><div style='width:" + TEXT_WIDTH + "px'>"
				+ plain.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") + "</div></html>";
	}

	private static JLabel text(String plain) {
		return new JLabel(html(plain));
	}

	private static JLabel note(String plain, Color color) {
		var label = text(plain);
		if (color != null) {
			label.setForeground(color);
		}
		return label;
	}

	private static Color warning() {
		Color c = UIManager.getColor("Component.warning.focusedBorderColor");
		return c != null ? c : new Color(0xE8A200);
	}

	private static Color dim() {
		Color c = UIManager.getColor("Label.disabledForeground");
		return c != null ? c : Color.GRAY;
	}

	private static JButton button(String text, Runnable action) {
		var button = new JButton(text);
		button.addActionListener(e -> action.run());
		return button;
	}

	private void lay(JComponent form, JButton... buttons) {
		var content = dialog.getContentPane();
		content.removeAll();
		var bar = new JPanel(new FlowLayout(FlowLayout.RIGHT));
		for (var b : buttons) {
			bar.add(b);
		}
		content.add(form, BorderLayout.CENTER);
		content.add(bar, BorderLayout.SOUTH);
		dialog.getRootPane().setDefaultButton(null);
		dialog.pack();
		var size = dialog.getSize();
		dialog.setSize(new Dimension(Math.max(size.width, 500), size.height));
		dialog.revalidate();
		dialog.repaint();
	}
}
