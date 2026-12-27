/*

	Copyright 2026 Sergio, Nuclr (https://nuclr.dev)

	Licensed under the Apache License, Version 2.0 (the "License");
	you may not use this file except in compliance with the License.
	You may obtain a copy of the License at

	http://www.apache.org/licenses/LICENSE-2.0

	Unless required by applicable law or agreed to in writing, software
	distributed under the License is distributed on an "AS IS" BASIS,
	WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
	See the License for the specific language governing permissions and
	limitations under the License.

*/
package dev.nuclr.plugin.core.panel.s3.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.platform.plugin.NuclrPluginCallback;
import dev.nuclr.platform.plugin.NuclrResource;
import dev.nuclr.plugin.core.panel.s3.S3Clients;
import dev.nuclr.plugin.core.panel.s3.S3Resource;
import dev.nuclr.plugin.core.panel.s3.actions.FakeS3;
import dev.nuclr.plugin.core.panel.s3.api.S3Client;
import dev.nuclr.plugin.core.panel.s3.api.S3ObjectEntry;
import dev.nuclr.plugin.core.panel.s3.auth.S3Profile;
import dev.nuclr.plugin.core.panel.s3.auth.S3ProfileStore;
import dev.nuclr.plugin.core.panel.s3.auth.SecretCache;
import dev.nuclr.plugin.core.panel.s3.ui.ConflictDialog.Action;

/**
 * Covers the ways a copy or move could lose data: a move deleting what it did not transfer, a
 * folder moved into itself, a destination overwritten against the chosen policy.
 */
class TransferSafetyTest {

	private static final String PROFILE = "transfer-safety";

	/** A callback with nobody behind it; {@link #afterItem} runs once, after the first item finishes. */
	private static final class Quiet implements NuclrPluginCallback {

		Runnable afterItem;
		private final AtomicBoolean ran = new AtomicBoolean();

		@Override
		public void onStart(String description) {
			if (afterItem != null && description.contains("1/") && ran.compareAndSet(false, true)) {
				afterItem.run();
			}
		}

		@Override
		public void onProgress(long current, long total) {
		}

		@Override
		public void onComplete() {
		}

		@Override
		public void onError(String description, Exception e) {
		}

		@Override
		public boolean isCancelled() {
			return false;
		}

		@Override
		public void onResult(Map<String, Object> result) {
		}

		@Override
		public boolean confirm(String title, String details, String diff) {
			return false;
		}
	}

	/** A local file or folder as the local file panel hands it over. */
	private static final class Local extends NuclrResource {
		private static final long serialVersionUID = 1L;

		Local(Path path, boolean folder) {
			super(path);
			setName(path.getFileName().toString());
			setFolder(folder);
		}

		@Override
		public InputStream openInputStream(OpenOption... options) throws java.io.IOException {
			return Files.newInputStream(getPath());
		}
	}

	private FakeS3 s3;
	private S3Client client;
	private final List<String> failures = new ArrayList<>();

	@BeforeEach
	void start(@TempDir Path home) throws Exception {
		s3 = new FakeS3();
		s3.bucket("docs").bucket("other");

		S3Profile profile = new S3Profile();
		profile.setId(PROFILE);
		profile.setName("Transfer safety");
		profile.setAuthMode(S3Profile.AuthMode.ACCESS_KEY);
		profile.setAccessKeyId("AKIAEXAMPLEEXAMPLE");
		profile.setRegion("us-east-1");
		profile.setEndpoint(s3.endpoint());
		profile.setPathStyleAccess(true);
		profile.setBucket("");
		var store = new S3ProfileStore(home.resolve("profiles.json"));
		store.upsert(profile);
		S3Clients.useStore(store);
		SecretCache.put(PROFILE, "not-a-real-secret", null);
		client = S3Clients.byProfileId(PROFILE);
	}

	@AfterEach
	void stop() {
		s3.close();
		S3Clients.useStore(S3ProfileStore.defaultStore());
	}

	private static NuclrResource folder(String bucket, String prefix) {
		return S3Resource.objectDir(PROFILE, bucket, prefix, S3ObjectEntry.lastSegment(prefix) + "/");
	}

	private static NuclrResource object(String bucket, String key) {
		return S3Resource.object(PROFILE, bucket, S3ObjectEntry.object(key, 1, -1, null, null));
	}

	private List<String> keys(String bucket) {
		return List.copyOf(s3.buckets.get(bucket).keySet());
	}

	// ---- 1: a move deletes only what it transferred ------------------------------------------

	@Test
	@DisplayName("Moving a folder out leaves a skipped file, and its folder, where they were")
	void moveOutKeepsSkippedFiles(@TempDir Path local) throws Exception {

		s3.put("docs", "a/keep.txt", "remote version").put("docs", "a/go.txt", "moved").put("docs", "a/", "");
		Files.createDirectories(local.resolve("a"));
		Files.writeString(local.resolve("a/keep.txt"), "local version");

		int moved = new S3CopyService(true).runDownload(List.of(folder("docs", "a/")), local, Action.SKIP, 4,
				new Quiet(), failures, null, null);

		assertEquals(1, moved);
		assertEquals("moved", Files.readString(local.resolve("a/go.txt")));
		assertEquals("local version", Files.readString(local.resolve("a/keep.txt")), "skipped means untouched");
		assertEquals("remote version", s3.text("docs", "a/keep.txt"), "the skipped original must survive the move");
		assertFalse(s3.has("docs", "a/go.txt"), "what was transferred is removed");
		assertTrue(s3.has("docs", "a/"), "the folder still holds something, so it stays");
		assertEquals(List.of(), failures);
	}

	@Test
	@DisplayName("Moving a folder out removes all of it when all of it arrived")
	void moveOutRemovesAWholeFolder(@TempDir Path local) throws Exception {

		s3.put("docs", "a/1.txt", "one").put("docs", "a/b/2.txt", "two").put("docs", "a/", "").put("docs", "a/b/", "")
				.put("docs", "z.txt", "unrelated");

		new S3CopyService(true).runDownload(List.of(folder("docs", "a/")), local, null, 4,
				new Quiet(), failures, null, null);

		assertEquals("two", Files.readString(local.resolve("a/b/2.txt")));
		assertEquals(List.of("z.txt"), keys("docs"));
		assertEquals(List.of(), failures);
	}

	@Test
	@DisplayName("A object that appears in the folder during a move is not deleted with it")
	void moveKeepsWhatArrivedMeanwhile(@TempDir Path local) throws Exception {

		s3.put("docs", "a/1.txt", "one").put("docs", "a/2.txt", "two");
		var callback = new Quiet();
		callback.afterItem = () -> s3.put("docs", "a/late.txt", "written by someone else");

		new S3CopyService(true).runDownload(List.of(folder("docs", "a/")), local, null, 1,
				callback, failures, null, null);

		assertEquals(List.of("a/late.txt"), keys("docs"));
		assertFalse(Files.exists(local.resolve("a/late.txt")));
	}

	@Test
	@DisplayName("A copy that fails part-way deletes nothing")
	void failedMoveDeletesNothing(@TempDir Path local) throws Exception {

		s3.put("docs", "a/1.txt", "one").put("docs", "a/2.txt", "two");
		// A directory where 2.txt should land: that download cannot be moved into place.
		Files.createDirectories(local.resolve("a/2.txt/blocker"));

		new S3CopyService(true).runDownload(List.of(folder("docs", "a/")), local, Action.OVERWRITE, 1,
				new Quiet(), failures, null, null);

		assertEquals(List.of("a/1.txt", "a/2.txt"), keys("docs"));
		assertEquals(1, failures.size(), failures.toString());
	}

	// ---- 2: overlapping destinations ---------------------------------------------------------

	@Test
	@DisplayName("A folder cannot be moved into itself")
	void folderIntoItself() {

		s3.put("docs", "a/1.txt", "one").put("docs", "a/b/2.txt", "two");

		int moved = new S3CopyService(true).runServerSideCopy(client, List.of(folder("docs", "a/")), "docs", "a/b/",
				null, 4, new Quiet(), failures, null, null);

		assertEquals(0, moved);
		assertEquals(List.of("a/1.txt", "a/b/2.txt"), keys("docs"), "nothing copied, nothing deleted");
		assertTrue(s3.copies.isEmpty());
		assertEquals(1, failures.size());
	}

	@Test
	@DisplayName("Moving a folder or a object onto itself is refused, and it survives")
	void ontoItself() {

		s3.put("docs", "a/1.txt", "one").put("docs", "top.txt", "top");

		var service = new S3CopyService(true);
		service.runServerSideCopy(client, List.of(folder("docs", "a/"), object("docs", "top.txt")), "docs", "",
				Action.OVERWRITE, 4, new Quiet(), failures, null, null);

		assertEquals(List.of("a/1.txt", "top.txt"), keys("docs"));
		assertTrue(s3.copies.isEmpty());
		assertEquals(2, failures.size());
	}

	@Test
	@DisplayName("A folder cannot be moved onto the folder it is inside, over objects of its own")
	void folderOntoItsOwnParent() {

		// a/a/ moved to the root becomes a/, so a/a/a/x would land on a/a/x, itself being moved.
		s3.put("docs", "a/a/x", "first").put("docs", "a/a/a/x", "second");

		new S3CopyService(true).runServerSideCopy(client, List.of(folder("docs", "a/a/")), "docs", "",
				Action.OVERWRITE, 1, new Quiet(), failures, null, null);

		assertEquals("first", s3.text("docs", "a/a/x"));
		assertEquals("second", s3.text("docs", "a/a/a/x"));
		assertEquals(2, keys("docs").size(), keys("docs").toString());
		assertEquals(1, failures.size());
	}

	@Test
	@DisplayName("No item of a run is written over a object another item of the run is read from")
	void destinationsNeverCoverSources() {

		// As from a search result: two rows from different folders, moved to the root together.
		s3.put("docs", "x", "top").put("docs", "b/x", "inner").put("docs", "b/y", "other");

		new S3CopyService(true).runServerSideCopy(client, List.of(object("docs", "b/x"), object("docs", "x"),
				object("docs", "b/y")), "docs", "", Action.OVERWRITE, 1, new Quiet(), failures, null, null);

		assertEquals("top", s3.text("docs", "x"), "x is a source of this run and must not be replaced");
		assertEquals("inner", s3.text("docs", "b/x"));
		assertEquals("other", s3.text("docs", "y"), "an unrelated item of the same run still moves");
		assertFalse(s3.has("docs", "b/y"));
	}

	@Test
	@DisplayName("Two sources bound for one name do not replace each other")
	void twoSourcesOneName() {

		s3.put("docs", "a/x", "from a").put("docs", "b/x", "from b");

		new S3CopyService(true).runServerSideCopy(client, List.of(object("docs", "a/x"), object("docs", "b/x")),
				"other", "", Action.RENAME, 1, new Quiet(), failures, null, null);

		assertEquals(2, keys("other").size(), keys("other").toString());
		assertEquals(List.of(), keys("docs"));
		assertEquals(java.util.Set.of("from a", "from b"),
				new java.util.HashSet<>(keys("other").stream().map(key -> s3.text("other", key)).toList()));
	}

	@Test
	@DisplayName("Overwrite is about what was there before: two incoming objects never share a name")
	void twoSourcesOneNameUnderOverwrite() {

		s3.put("docs", "a/x", "from a").put("docs", "b/x", "from b").put("other", "x", "was there");

		new S3CopyService(true).runServerSideCopy(client, List.of(object("docs", "a/x"), object("docs", "b/x")),
				"other", "", Action.OVERWRITE, 1, new Quiet(), failures, null, null);

		assertEquals(2, keys("other").size(), keys("other").toString());
		assertEquals(java.util.Set.of("from a", "from b"),
				new java.util.HashSet<>(keys("other").stream().map(key -> s3.text("other", key)).toList()));
		assertEquals("from a", s3.text("other", "x"), "the first one replaces what was there, as asked");
		assertEquals(List.of(), keys("docs"));
		assertEquals(List.of(), failures);
	}

	@Test
	@DisplayName("Two folders of one name merge without their objects replacing each other")
	void twoFoldersOneName() {

		for (Action policy : List.of(Action.OVERWRITE, Action.SKIP)) {
			s3.buckets.get("docs").clear();
			s3.buckets.get("other").clear();
			s3.put("docs", "a/f/x", "from a").put("docs", "b/f/x", "from b").put("docs", "b/f/y", "only b");

			new S3CopyService(true).runServerSideCopy(client, List.of(folder("docs", "a/f/"), folder("docs", "b/f/")),
					"other", "", policy, 1, new Quiet(), failures, null, null);

			assertEquals(3, keys("other").size(), policy + " " + keys("other"));
			assertEquals(java.util.Set.of("from a", "from b", "only b"),
					new java.util.HashSet<>(keys("other").stream().map(key -> s3.text("other", key)).toList()));
			assertEquals(List.of(), keys("docs"), policy.toString());
		}
		assertEquals(List.of(), failures);
	}

	@Test
	@DisplayName("Two uploaded files of one name both arrive")
	void twoUploadsOneName(@TempDir Path local) throws Exception {

		Files.createDirectories(local.resolve("a/site"));
		Files.createDirectories(local.resolve("b/site"));
		Files.writeString(local.resolve("a/x.txt"), "from a");
		Files.writeString(local.resolve("b/x.txt"), "from b");
		Files.writeString(local.resolve("a/site/i.html"), "site a");
		Files.writeString(local.resolve("b/site/i.html"), "site b");

		new S3CopyService(false).runUpload(client, "docs", "", List.of(new Local(local.resolve("a/x.txt"), false),
				new Local(local.resolve("b/x.txt"), false), new Local(local.resolve("a/site"), true),
				new Local(local.resolve("b/site"), true)), Action.OVERWRITE, Map.of(), 1, new Quiet(), failures);

		assertEquals(4, keys("docs").size(), keys("docs").toString());
		assertEquals(java.util.Set.of("from a", "from b", "site a", "site b"),
				new java.util.HashSet<>(keys("docs").stream().map(key -> s3.text("docs", key)).toList()));
		assertEquals(List.of(), failures);
	}

	@Test
	@DisplayName("A key already planned by the run is renamed whatever the policy")
	void plannedKeysAreNeverReused() {
		for (Action policy : Action.values()) {
			S3CopyService.Settled settled = S3CopyService.settle("", "a/b.txt", key -> false,
					key -> key.equals("a/b.txt"), () -> "", () -> "", policy, null);
			assertFalse(settled.cancelled(), policy.toString());
			assertTrue(settled.key().startsWith("a/") && !settled.key().equals("a/b.txt"), policy + " " + settled.key());
		}
	}

	@Test
	@DisplayName("A destination that cannot be checked is not written over")
	void uncheckableDestination() {

		s3.put("docs", "x", "source");

		// The bucket is gone: the question "is x there" has no answer.
		new S3CopyService(true).runServerSideCopy(client, List.of(object("docs", "x")), "missing", "",
				Action.OVERWRITE, 1, new Quiet(), failures, null, null);

		assertEquals("source", s3.text("docs", "x"));
		assertTrue(s3.copies.isEmpty());
		assertEquals(1, failures.size());
	}

	@Test
	@DisplayName("A rename on the way out never lands on the name of a later item")
	void localRenameCollision(@TempDir Path local) throws Exception {

		s3.put("docs", "a/x.txt", "one").put("docs", "a/x (1).txt", "two");
		Files.createDirectories(local.resolve("a"));
		Files.writeString(local.resolve("a/x.txt"), "original");

		new S3CopyService(true).runDownload(List.of(folder("docs", "a/")), local, Action.RENAME, 1,
				new Quiet(), failures, null, null);

		try (var list = Files.list(local.resolve("a"))) {
			List<Path> files = list.toList();
			assertEquals(3, files.size(), files.toString());
			var contents = new java.util.HashSet<String>();
			for (Path file : files) {
				contents.add(Files.readString(file));
			}
			assertEquals(java.util.Set.of("original", "one", "two"), contents);
		}
		assertEquals(List.of(), keys("docs"));
		assertEquals(List.of(), failures);
	}

	@Test
	@DisplayName("Two objects whose names differ only in case stay two files, whatever the policy")
	void caseOnlyNamesStayApart(@TempDir Path local) throws Exception {

		s3.put("docs", "a/Report.txt", "upper").put("docs", "a/report.txt", "lower");

		new S3CopyService(true).runDownload(List.of(folder("docs", "a/")), local, Action.OVERWRITE, 1,
				new Quiet(), failures, null, null);

		try (var list = Files.list(local.resolve("a"))) {
			List<Path> files = list.toList();
			assertEquals(2, files.size(), files.toString());
			var contents = new java.util.HashSet<String>();
			for (Path file : files) {
				contents.add(Files.readString(file));
			}
			assertEquals(java.util.Set.of("upper", "lower"), contents);
		}
		assertEquals(List.of(), keys("docs"));
	}

	@Test
	@DisplayName("The same names in another bucket are a different place")
	void overlapIsPerBucket() {

		assertFalse(S3CopyService.overlaps("docs", "a/", true, "other", "a/b/a/"));
		assertTrue(S3CopyService.overlaps("docs", "a/", true, "docs", "a/b/a/"));
		assertTrue(S3CopyService.overlaps("docs", "a/", true, "docs", "a/"));
		assertFalse(S3CopyService.overlaps("docs", "a/", true, "docs", "ab/a/"));
		assertTrue(S3CopyService.overlaps("docs", "a/a/", true, "docs", "a/"), "onto a folder it is inside");
		assertFalse(S3CopyService.overlaps("docs", "a.txt", false, "docs", "b/a.txt"));

		s3.put("docs", "a/1.txt", "one").put("docs", "a/", "");
		new S3CopyService(true).runServerSideCopy(client, List.of(folder("docs", "a/")), "other", "", null, 4,
				new Quiet(), failures, null, null);

		assertEquals(List.of(), keys("docs"));
		assertEquals("one", s3.text("other", "a/1.txt"));
		assertEquals(List.of(), failures);
	}

	@Test
	@DisplayName("A large upload whose source ends early is refused, not saved truncated")
	void truncatedUploadIsNotSaved() {

		byte[] arrived = new byte[1024];
		long declared = 65L * 1024 * 1024;

		var result = client.upload("docs", "big.bin", () -> new java.io.ByteArrayInputStream(arrived), declared,
				null, null);

		assertFalse(result.isOk());
		assertFalse(s3.has("docs", "big.bin"), "a short object must not look like a finished upload");
		assertEquals(List.of("docs/big.bin"), s3.aborted, "the parts already sent are thrown away");
	}

	// ---- 3: the chosen policy applies to every destination key --------------------------------

	@Test
	@DisplayName("Skip keeps the destination, and a move then keeps the source")
	void serverSideSkip() {

		s3.put("docs", "a/same.txt", "new").put("docs", "a/fresh.txt", "fresh").put("other", "a/same.txt", "old")
				.put("docs", "one.txt", "new one").put("other", "one.txt", "old one");

		new S3CopyService(true).runServerSideCopy(client, List.of(folder("docs", "a/"), object("docs", "one.txt")),
				"other", "", Action.SKIP, 4, new Quiet(), failures, null, null);

		assertEquals("old", s3.text("other", "a/same.txt"));
		assertEquals("old one", s3.text("other", "one.txt"));
		assertEquals("fresh", s3.text("other", "a/fresh.txt"));
		assertEquals(List.of("a/same.txt", "one.txt"), keys("docs"), "skipped originals stay; the moved one is gone");
		assertEquals(List.of(), failures);
	}

	@Test
	@DisplayName("Overwrite replaces the destination")
	void serverSideOverwrite() {

		s3.put("docs", "a/same.txt", "new").put("other", "a/same.txt", "old");

		new S3CopyService(false).runServerSideCopy(client, List.of(folder("docs", "a/")), "other", "",
				Action.OVERWRITE, 4, new Quiet(), failures, null, null);

		assertEquals("new", s3.text("other", "a/same.txt"));
		assertEquals("new", s3.text("docs", "a/same.txt"), "a copy leaves the source");
	}

	@Test
	@DisplayName("Rename writes beside the destination, never over it")
	void serverSideRename() {

		s3.put("docs", "a/same.txt", "new").put("other", "a/same.txt", "old")
				.put("docs", "one.txt", "new one").put("other", "one.txt", "old one");

		new S3CopyService(false).runServerSideCopy(client, List.of(folder("docs", "a/"), object("docs", "one.txt")),
				"other", "", Action.RENAME, 4, new Quiet(), failures, null, null);

		assertEquals("old", s3.text("other", "a/same.txt"));
		assertEquals("old one", s3.text("other", "one.txt"));
		assertEquals(4, keys("other").size(), keys("other").toString());
		List<String> added = new ArrayList<>(keys("other"));
		added.removeAll(List.of("a/same.txt", "one.txt"));
		assertEquals(2, added.size());
		assertTrue(added.stream().anyMatch(key -> key.startsWith("a/") && "new".equals(s3.text("other", key))), added.toString());
		assertTrue(added.stream().anyMatch(key -> "new one".equals(s3.text("other", key))), added.toString());
	}

	@Test
	@DisplayName("Uploading a folder honours the policy for every file inside it")
	void directoryUploadSkips(@TempDir Path local) throws Exception {

		Files.createDirectories(local.resolve("site/css"));
		Files.writeString(local.resolve("site/index.html"), "new index");
		Files.writeString(local.resolve("site/css/main.css"), "new css");
		s3.put("docs", "site/index.html", "old index");

		new S3CopyService(false).runUpload(client, "docs", "", List.of(new Local(local.resolve("site"), true)),
				Action.SKIP, Map.of(), 4, new Quiet(), failures);

		assertEquals("old index", s3.text("docs", "site/index.html"));
		assertEquals("new css", s3.text("docs", "site/css/main.css"));

		new S3CopyService(false).runUpload(client, "docs", "", List.of(new Local(local.resolve("site"), true)),
				Action.OVERWRITE, Map.of(), 4, new Quiet(), failures);

		assertEquals("new index", s3.text("docs", "site/index.html"));
		assertEquals(List.of(), failures);
	}

	@Test
	@DisplayName("A free destination is written without a question; a cancel stops everything")
	void settling() {

		assertEquals(new S3CopyService.Settled(false, "a/b.txt"),
				S3CopyService.settle("", "a/b.txt", key -> false, key -> false, () -> "", () -> "", null, null));
		assertEquals(new S3CopyService.Settled(true, null),
				S3CopyService.settle("", "a/b.txt", key -> true, key -> false, () -> "", () -> "", Action.CANCEL, null));
		assertNull(S3CopyService.settle("", "a/b.txt", key -> true, key -> false, () -> "", () -> "", Action.SKIP, null).key());

		S3CopyService.Settled renamed = S3CopyService.settle("", "a/b.txt",
				key -> key.equals("a/b.txt"), key -> false, () -> "", () -> "", Action.RENAME, null);
		assertTrue(renamed.key().startsWith("a/") && !renamed.key().equals("a/b.txt"), renamed.key());
	}
}
