// Writes src/main/resources/retroconvert/game-b1.7.3.jar: every class of the merged
// b1.7.3 game under calamus gen2 names, with members and signatures but no code.
// Verifier uses it in game, where only one side's classes exist. b1.7.3 never
// changes, so this is run once.
//
//   java -cp <asm.jar> tools/GameIndex.java <merged calamus-gen2 intermediary jar>
//
// The input is what loom produces for this project, under
// ~/.gradle/caches/fabric-loom/minecraftMaven/net/minecraft/minecraft-merged-calamus-gen2-intermediary-v2-intermediary/

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;

public class GameIndex {
	public static void main(String[] args) throws Exception {
		Map<String, byte[]> classes = new TreeMap<>();
		try (ZipFile game = new ZipFile(args[0])) {
			for (ZipEntry entry : java.util.Collections.list(game.entries())) {
				if (entry.getName().startsWith("net/minecraft/") && entry.getName().endsWith(".class")) {
					try (InputStream in = game.getInputStream(entry)) {
						ClassWriter writer = new ClassWriter(0);
						new ClassReader(in).accept(writer, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
						classes.put(entry.getName(), writer.toByteArray());
					}
				}
			}
		}
		Path out = Paths.get("src/main/resources/retroconvert/game-b1.7.3.jar");
		try (OutputStream file = Files.newOutputStream(out); ZipOutputStream zip = new ZipOutputStream(file)) {
			for (Map.Entry<String, byte[]> e : classes.entrySet()) {
				ZipEntry entry = new ZipEntry(e.getKey());
				entry.setTime(315532800000L);
				zip.putNextEntry(entry);
				zip.write(e.getValue());
			}
		}
		System.out.println(classes.size() + " classes, " + Files.size(out) + " bytes -> " + out);
	}
}
