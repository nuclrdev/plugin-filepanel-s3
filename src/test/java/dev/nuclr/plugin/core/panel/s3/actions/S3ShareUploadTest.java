package dev.nuclr.plugin.core.panel.s3.actions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.TreeMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.plugin.core.panel.s3.S3Clients;
import dev.nuclr.plugin.core.panel.s3.auth.S3Profile;
import dev.nuclr.plugin.core.panel.s3.auth.SecretCache;
import dev.nuclr.plugin.core.panel.s3.share.S3Share;

/** Sharing to S3 end to end against the fake server: uploads, then presigned links to each file. */
class S3ShareUploadTest {

	private final FakeS3 s3 = new FakeS3();

	S3ShareUploadTest() throws Exception {
	}

	@AfterEach
	void close() {
		s3.close();
	}

	@Test
	void uploadsEveryFileAndLinksToIt(@TempDir Path dir) throws Exception {
		s3.buckets.put("shares", new TreeMap<>());
		var profile = new S3Profile();
		profile.setId("share-id");
		profile.setAuthMode(S3Profile.AuthMode.ACCESS_KEY);
		profile.setAccessKeyId("AKIAEXAMPLEEXAMPLE");
		profile.setRegion("us-east-1");
		profile.setEndpoint(s3.endpoint());
		profile.setPathStyleAccess(true);
		SecretCache.put("share-id", "not-a-real-secret", null);
		Path a = Files.writeString(dir.resolve("a.txt"), "hello");
		Path b = Files.writeString(dir.resolve("b.txt"), "world!");
		var items = List.of(new S3Share.Item("a.txt", 5, () -> Files.newInputStream(a)),
				new S3Share.Item("b.txt", 6, () -> Files.newInputStream(b)));

		var result = S3Share.share(S3Clients.get(profile), "shares", "shared/x/", items, Duration.ofDays(1),
				(name, done, total) -> {
				}, () -> false);

		assertTrue(result.isOk(), () -> String.valueOf(result));
		assertEquals(List.of("shares/shared/x/a.txt", "shares/shared/x/b.txt"), s3.uploads);
		var shared = result.orNull();
		assertEquals(2, shared.links().size());
		String link = shared.links().get(0).uri().toString();
		assertTrue(link.startsWith(s3.endpoint() + "/shares/shared/x/a.txt?X-Amz-Algorithm=AWS4-HMAC-SHA256"), link);
		assertTrue(link.contains("X-Amz-Expires=86400"), link);
		assertTrue(link.contains("X-Amz-Signature="), link);
		assertNull(shared.credentialsExpire(), "long-lived keys sign links that last as long as asked");
	}
}
