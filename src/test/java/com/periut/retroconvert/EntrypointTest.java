package com.periut.retroconvert;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/** {@code init} belongs to OSL on ornithe: a babric mod's plain fabric initializer must not stay under it. */
class EntrypointTest {
	private static byte[] type(String name, String superName, String... interfaces) {
		ClassWriter writer = new ClassWriter(0);
		writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, superName, interfaces);
		writer.visitEnd();
		return writer.toByteArray();
	}

	private static Object entrypoints(String declared) throws IOException {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("fabric.mod.json", TestJars.utf8("{\"schemaVersion\":1,\"id\":\"m\",\"entrypoints\":" + declared + "}"));
		entries.put("a/Plain.class", type("a/Plain", "java/lang/Object", "net/fabricmc/api/ModInitializer"));
		entries.put("a/Child.class", type("a/Child", "a/Plain"));
		entries.put("a/Osl.class", type("a/Osl", "java/lang/Object", "net/ornithemc/osl/entrypoints/api/ModInitializer"));
		byte[] out = new JarConverter(TestJars.tokens()).convert(entries);
		byte[] json = JarConverter.readEntries(new ByteArrayInputStream(out)).get("fabric.mod.json");
		return ((Map<?, ?>) MiniJson.parse(new String(json, StandardCharsets.UTF_8).trim())).get("entrypoints");
	}

	@Test
	void fabricInitializersLeaveOslsKeys() throws IOException {
		Map<?, ?> moved = (Map<?, ?>) entrypoints("{\"init\":[\"a.Plain\",\"a.Osl\",\"a.Child\",\"a.Plain::go\"],\"main\":[\"a.Plain\"]}");
		assertEquals(Arrays.asList("a.Osl", "a.Plain::go"), moved.get("init"));
		assertEquals(Arrays.asList("a.Plain", "a.Child"), moved.get("main"));
	}

	@Test
	void anEmptiedKeyGoes() throws IOException {
		Map<?, ?> moved = (Map<?, ?>) entrypoints("{\"init\":[{\"value\":\"a.Plain\"}]}");
		assertEquals(null, moved.get("init"));
		assertEquals(1, ((java.util.List<?>) moved.get("main")).size());
	}
}
