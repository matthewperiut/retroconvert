package com.periut.retroconvert;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * The real releases, from the real maven: the newest of each upstream mod and
 * the one before it must convert and verify. Needs the network (about 80 MB the
 * first time, then cached in build/upstream-cache).
 *
 *   ./gradlew test -PupstreamTests
 *
 * The bundled game index has no method bodies, so injection points are only
 * checked when the merged calamus-gen2 game jar is named as well:
 * -PgameJar=/path/to/minecraft-merged-calamus-gen2-intermediary-....jar
 */
@EnabledIfSystemProperty(named = "retroconvert.upstreamTests", matches = "true")
class RealUpstreamTest {
	private static final Path CACHE = Paths.get("build", "upstream-cache");

	private static Verifier.Platform platform() throws IOException {
		Verifier.Platform bundled = Verifier.runtime(RealUpstreamTest.class.getClassLoader());
		String gameJar = System.getProperty("retroconvert.gameJar");
		if (gameJar == null) {
			return bundled;
		}
		Map<String, byte[]> game;
		try (InputStream in = Files.newInputStream(Paths.get(gameJar))) {
			game = JarConverter.readEntries(in);
		}
		return name -> name.startsWith("net/minecraft/") ? game.get(name + ".class") : bundled.find(name);
	}

	@Test
	void currentAndPreviousReleasesVerify() throws Exception {
		Verifier.Platform platform = platform();
		Upstream.Fetcher network = (url, timeout) -> Downloader.get(url, timeout, null);
		Converter.Log log = new Converter.Log() {
			@Override
			public void info(String message) {
				System.out.println(message);
			}

			@Override
			public void warn(String message, Throwable t) {
				System.out.println(message);
			}
		};
		JarConverter converter = new JarConverter(TestJars.tokens());
		Files.createDirectories(CACHE);
		try (DirectoryStream<Path> stale = Files.newDirectoryStream(CACHE, "*.rejected.txt")) {
			for (Path report : stale) {
				Files.delete(report);
			}
		}
		for (Upstream.Mod mod : Upstream.MODS) {
			List<String> versions = new Upstream(CACHE, converter, platform, log, network).versions(mod);
			for (String version : versions.subList(0, 2)) {
				// a maven that lists only this release, so it is the one that gets built
				Upstream.Fetcher only = (url, timeout) -> url.endsWith("maven-metadata.xml")
						? ("<version>" + version + "</version>").getBytes(StandardCharsets.UTF_8)
						: network.get(url, timeout);
				Upstream.Build build = new Upstream(CACHE, converter, platform, log, only).best(mod, null, null, null);
				assertEquals(version, build.version);
				System.out.println("verified " + mod.artifact + " " + version);
			}
			// put the full version list back in the cache
			new Upstream(CACHE, converter, platform, log, network).versions(mod);
		}
	}
}
