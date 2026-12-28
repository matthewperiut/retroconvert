package com.periut.retroconvert;

import static com.periut.retroconvert.TestJars.utf8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

class VerifierTest {
	private static final String WORLD = "net/minecraft/unmapped/C_64041439";

	/** a mixin into World with one @Shadow field and one @Inject of the given targets */
	private static byte[] mixinMod(String shadowField, String injectInto) throws IOException {
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		writer.visit(Opcodes.V1_8, Opcodes.ACC_ABSTRACT, "example/WorldMixin", null, "java/lang/Object", null);
		AnnotationVisitor mixin = writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
		AnnotationVisitor values = mixin.visitArray("value");
		values.visit(null, Type.getObjectType(WORLD));
		values.visitEnd();
		mixin.visitEnd();
		writer.visitField(Opcodes.ACC_PRIVATE, shadowField, "I", null, null)
				.visitAnnotation("Lorg/spongepowered/asm/mixin/Shadow;", true).visitEnd();
		MethodVisitor method = writer.visitMethod(Opcodes.ACC_PRIVATE, "hook", "()V", null, null);
		AnnotationVisitor inject = method
				.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;", true);
		AnnotationVisitor targets = inject.visitArray("method");
		targets.visit(null, injectInto);
		targets.visitEnd();
		inject.visitEnd();
		method.visitCode();
		method.visitInsn(Opcodes.RETURN);
		method.visitMaxs(0, 1);
		method.visitEnd();
		writer.visitEnd();

		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("fabric.mod.json",
				utf8("{\"schemaVersion\":1,\"id\":\"x\",\"version\":\"1\",\"mixins\":[\"x.mixins.json\"]}"));
		entries.put("x.mixins.json", utf8(
				"{\"package\":\"example\",\"mixins\":[\"WorldMixin\"],\"injectors\":{\"defaultRequire\":1}}"));
		entries.put("example/WorldMixin.class", writer.toByteArray());
		return TestJars.zip(entries);
	}

	private static Verifier.Report verify(byte[] jar) throws IOException {
		return Verifier.verify(Collections.singletonMap("x.jar", jar),
				Verifier.runtime(VerifierTest.class.getClassLoader()));
	}

	/** a real int field of World and a real method, read from the bundled index */
	private static String[] realMembers() throws IOException {
		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(
				Verifier.runtime(VerifierTest.class.getClassLoader()).find(WORLD)).accept(node, 0);
		String field = node.fields.stream().filter(f -> f.desc.equals("I")).findFirst().get().name;
		String method = node.methods.stream().filter(m -> m.name.startsWith("m_")).findFirst().get().name;
		return new String[] { field, method };
	}

	@Test
	void resolvingMixinPasses() throws IOException {
		String[] real = realMembers();
		Verifier.Report report = verify(mixinMod(real[0], real[1]));
		assertEquals(Collections.emptySet(), report.errors);
	}

	@Test
	void namesTheMixinMembersThatDoNotResolve() throws IOException {
		Verifier.Report report = verify(mixinMod("f_00000000", "m_00000000"));
		assertEquals(2, report.errors.size(), report.errors.toString());
		assertTrue(report.errors.toString().contains("f_00000000"));
		assertTrue(report.errors.toString().contains("m_00000000"));
	}

	@Test
	void inheritedLibraryMethodsAreRenamed() throws IOException {
		// JsonRootNode.getFields() is declared on JsonNode
		RetroRemapper remapper = new RetroRemapper(TestJars.tokens(), Collections.emptyMap());
		assertEquals("m_13397220",
				remapper.mapMethodName("argo/jdom/JsonRootNode", "getFields", "()Ljava/util/Map;"));
	}
}
