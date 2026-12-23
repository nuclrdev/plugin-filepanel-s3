package dev.nuclr.plugin.core.panel.s3.share;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.plugin.core.panel.s3.Messages;
import dev.nuclr.plugin.core.panel.s3.auth.S3Profile;
import dev.nuclr.platform.plugin.NuclrResource;

class S3ShareTest {

	@TempDir
	Path dir;

	@BeforeAll
	static void english() {
		Messages.use(Locale.ENGLISH);
	}

	static final class Res extends NuclrResource {
		private static final long serialVersionUID = 1L;

		Res(Path path, String name, boolean folder) {
			super(path);
			setName(name);
			setFolder(folder);
		}

		@Override
		public java.io.InputStream openInputStream(java.nio.file.OpenOption... options) {
			throw new UnsupportedOperationException();
		}
	}

	@Test
	void withoutAConnectionS3CannotBePicked() {
		var answer = S3Share.describe(List.of(new Res(null, "a.txt", false)), 0);
		assertEquals("Add an S3 connection first: Alt+F1 > S3 Remote Panel.", answer.get(S3Share.UNAVAILABLE_KEY));
	}

	@Test
	void foldersAreLeftOutAndFoldersAloneCannotGo() {
		var mixed = S3Share.describe(List.of(new Res(null, "a.txt", false), new Res(null, "dir", true)), 1);
		assertEquals("Left out: 1 folder", mixed.get(S3Share.WARNING_KEY));
		assertFalse(mixed.containsKey(S3Share.UNAVAILABLE_KEY));
		var folders = S3Share.describe(List.of(new Res(null, "dir", true)), 1);
		assertTrue(folders.containsKey(S3Share.UNAVAILABLE_KEY));
	}

	@Test
	void itemsAreFilesWithNamesThatAreOneKeySegmentAndUnique() throws Exception {
		Path a = Files.writeString(dir.resolve("a.txt"), "hello");
		var items = S3Share.items(List.of(new Res(a, "a.txt", false), new Res(a, "a.txt", false),
				new Res(null, "x/y.txt", false), new Res(dir, "dir", true)));
		assertEquals(List.of("a.txt", "a (2).txt", "x_y.txt"), items.stream().map(S3Share.Item::name).toList());
		assertEquals(5, items.get(0).size());
		assertEquals(-1, items.get(2).size(), "a pathless resource with length 0 is not known to be empty");
	}

	@Test
	void eachShareGetsAFolderOfItsOwnUnderTheProfilePrefix() {
		var profile = new S3Profile();
		profile.setPrefix("team");
		String folder = S3Share.folder(profile, Instant.parse("2026-12-23T10:00:00Z"));
		assertTrue(folder.matches("team/shared/2026-12-23-[a-z2-9]{6}/"), folder);
		assertEquals("a/b/", S3Share.normaliseFolder(" /a/b "));
		assertEquals("", S3Share.normaliseFolder("/"));
	}
}
