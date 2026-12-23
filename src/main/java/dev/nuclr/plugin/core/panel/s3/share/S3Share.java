package dev.nuclr.plugin.core.panel.s3.share;

import static dev.nuclr.plugin.core.panel.s3.Messages.tr;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import dev.nuclr.plugin.core.panel.s3.S3Error;
import dev.nuclr.plugin.core.panel.s3.api.S3Client;
import dev.nuclr.plugin.core.panel.s3.api.S3Result;
import dev.nuclr.plugin.core.panel.s3.auth.S3Profile;
import dev.nuclr.platform.plugin.NuclrResource;

/**
 * S3 as one of Commander's share destinations: the files go into a bucket of the user's, under a
 * folder of their own, and each gets a presigned link that works until it expires. Nothing is
 * made public; the bucket's own settings stay as they are.
 */
public final class S3Share {

	/** Commander's Share action, run on the template once its secret check is done. */
	public static final String SHARE_FILES = "share.files";
	/** Commander's share popup asks what sharing the selection here would mean. */
	public static final String SHARE_DESCRIBE = "share.describe";
	/** {@link #SHARE_FILES} data: the window to open over. */
	public static final String OWNER_KEY = "owner";

	static final String DESCRIPTION_KEY = "share.description";
	static final String DETAILS_KEY = "share.details";
	static final String WARNING_KEY = "share.warning";
	static final String UNAVAILABLE_KEY = "share.unavailable";

	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
	private static final String ALPHABET = "abcdefghijkmnpqrstuvwxyz23456789";
	private static final SecureRandom RANDOM = new SecureRandom();

	/** How long a link lasts; a presigned link cannot outlive seven days. */
	public enum Expiry {
		HOUR(Duration.ofHours(1)), DAY(Duration.ofDays(1)), WEEK(Duration.ofDays(7));

		private final Duration duration;

		Expiry(Duration duration) {
			this.duration = duration;
		}

		public Duration duration() {
			return duration;
		}

		/** The words for it, as the user picks it. */
		public String label() {
			return tr("share.expiry." + name().toLowerCase(java.util.Locale.ROOT));
		}
	}

	/** One file to upload. */
	public record Item(String name, long size, S3Client.BodySource body) {
	}

	/** One shared file and its link. */
	public record Link(String name, URI uri) {
	}

	/**
	 * What was shared.
	 *
	 * @param links             one per file
	 * @param credentialsExpire when the temporary credentials that signed the links expire, taking
	 *                          the links with them; {@code null} for long-lived keys
	 */
	public record Shared(List<Link> links, Instant credentialsExpire) {

		/** The links, one per line, as they go on the clipboard. */
		public String text() {
			var out = new StringBuilder();
			for (var link : links) {
				out.append(link.uri()).append(System.lineSeparator());
			}
			return out.toString().strip();
		}
	}

	/** Byte progress over the whole share. */
	public interface Progress {
		void update(String name, long done, long total);
	}

	private S3Share() {
	}

	/**
	 * What sharing these resources to S3 would mean, for Commander's share popup. Answered from
	 * what is known here, never the network: the popup waits two seconds at most.
	 *
	 * @param resources the selection
	 * @param profiles  how many S3 connections there are
	 */
	public static Map<String, Object> describe(List<NuclrResource> resources, int profiles) {
		var out = new LinkedHashMap<String, Object>();
		out.put(DESCRIPTION_KEY, tr("share.describe.text"));
		out.put(DETAILS_KEY, List.of(tr("share.describe.bucket"), tr("share.describe.days"), tr("share.describe.stay")));
		if (profiles == 0) {
			out.put(UNAVAILABLE_KEY, tr("share.describe.no.profile"));
			return out;
		}
		int folders = 0;
		int files = 0;
		for (var resource : resources == null ? List.<NuclrResource>of() : resources) {
			if (resource == null) {
				continue;
			}
			if (resource.isFolder()) {
				folders++;
			} else {
				files++;
			}
		}
		if (files == 0 && folders > 0) {
			out.put(UNAVAILABLE_KEY, tr("share.describe.only.folders"));
		} else if (folders > 0) {
			out.put(WARNING_KEY, tr("share.describe.folders", folders));
		}
		return out;
	}

	/** The files of a selection; folders are left out. */
	public static List<Item> items(List<NuclrResource> resources) {
		var out = new ArrayList<Item>();
		var names = new java.util.HashSet<String>();
		for (var resource : resources == null ? List.<NuclrResource>of() : resources) {
			if (resource == null || resource.isFolder()) {
				continue;
			}
			String name = unique(safeName(resource), names);
			long size = size(resource);
			out.add(new Item(name, size, () -> open(resource)));
		}
		return out;
	}

	/**
	 * A folder of this share's own, so nothing already in the bucket is overwritten: under the
	 * profile's prefix, {@code shared/<day>-<six letters>/}.
	 */
	public static String folder(S3Profile profile, Instant now) {
		var random = new StringBuilder();
		for (int i = 0; i < 6; i++) {
			random.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
		}
		String prefix = profile == null ? "" : profile.effectivePrefix();
		return prefix + "shared/" + DAY.format(now) + "-" + random + "/";
	}

	/** A folder as the user typed it: no leading slash, one trailing slash, or none at the root. */
	public static String normaliseFolder(String folder) {
		String out = folder == null ? "" : folder.trim().replace('\\', '/');
		while (out.startsWith("/")) {
			out = out.substring(1);
		}
		return out.isEmpty() || out.endsWith("/") ? out : out + "/";
	}

	/**
	 * Upload every item and presign a link to each.
	 *
	 * @return the links, or the first failure; {@link S3Error.Cancelled} when cancelled
	 */
	public static S3Result<Shared> share(S3Client client, String bucket, String folder, List<Item> items,
			Duration expires, Progress progress, BooleanSupplier cancelled) {
		long total = 0;
		for (var item : items) {
			total += Math.max(0, item.size());
		}
		long[] done = { 0 };
		long all = total;
		var links = new ArrayList<Link>();
		Instant credentialsExpire = null;
		for (var item : items) {
			if (cancelled.getAsBoolean()) {
				return S3Result.err(new S3Error.Cancelled());
			}
			String key = folder + item.name();
			long before = done[0];
			var uploaded = client.upload(bucket, key, item.body(), item.size(),
					(transferred, size) -> {
						done[0] = before + transferred;
						progress.update(item.name(), done[0], all);
					}, cancelled);
			if (!uploaded.isOk()) {
				return uploaded.propagate();
			}
			done[0] = before + Math.max(0, item.size());
			var presigned = client.presignGet(bucket, key, expires);
			if (!presigned.isOk()) {
				return presigned.propagate();
			}
			links.add(new Link(item.name(), presigned.orNull().uri()));
			if (presigned.orNull().credentialsExpire() != null) {
				credentialsExpire = presigned.orNull().credentialsExpire();
			}
		}
		return S3Result.ok(new Shared(List.copyOf(links), credentialsExpire));
	}

	private static String safeName(NuclrResource resource) {
		String name = resource.getName();
		if ((name == null || name.isBlank()) && resource.getPath() != null && resource.getPath().getFileName() != null) {
			name = resource.getPath().getFileName().toString();
		}
		if (name == null || name.isBlank()) {
			name = "file";
		}
		// A name is one key segment: no folders of its own.
		return name.replace('\\', '_').replace('/', '_');
	}

	private static String unique(String name, java.util.Set<String> taken) {
		String candidate = name;
		int dot = name.lastIndexOf('.');
		String stem = dot > 0 ? name.substring(0, dot) : name;
		String ext = dot > 0 ? name.substring(dot) : "";
		for (int i = 2; !taken.add(candidate); i++) {
			candidate = stem + " (" + i + ")" + ext;
		}
		return candidate;
	}

	/** The size when it can be known; a resource without a path may say 0 and not mean it. */
	private static long size(NuclrResource resource) {
		if (resource.getPath() != null) {
			try {
				return Files.size(resource.getPath());
			} catch (IOException | UnsupportedOperationException e) {
				return -1;
			}
		}
		return resource.getLength() > 0 ? resource.getLength() : -1;
	}

	private static InputStream open(NuclrResource resource) throws IOException {
		if (resource.getPath() != null) {
			try {
				return Files.newInputStream(resource.getPath());
			} catch (UnsupportedOperationException e) {
				// A path on a file system that cannot be read this way; ask the resource instead.
			}
		}
		try {
			return resource.openInputStream();
		} catch (IOException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException(e.getMessage(), e);
		}
	}
}
