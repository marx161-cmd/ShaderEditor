package com.termux.shadereditor.service;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/** v157 PROGRAM HOST: declaration parsing, the wrapper's argument list, the pid file (the wrapper's process behaviour
 * is tested on the host by app/src/test/scripts/program_host_wrapper_test.py). */
public class ProgramHostTest {
	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@Test
	public void parse() {
		assertNull(ProgramHost.parse(null));
		assertNull(ProgramHost.parse("void main() {}"));
		assertEquals("~/bin/orrery-brain --auto", ProgramHost.parse(
				"#version 300 es\n#define FEED orrery\n#define HOST_PROGRAM   ~/bin/orrery-brain --auto  // the brain\n"));
		assertEquals("a", ProgramHost.parse("#define HOST_PROGRAM a\n#define HOST_PROGRAM b\n"));   // first wins
		assertNull(ProgramHost.parse("#define HOST_PROGRAM   // nothing\n"));
		assertNull(ProgramHost.parse("// #define HOST_PROGRAM x\n"));
		assertNull(ProgramHost.parse("#define HOST_PROGRAMX y\n"));
	}

	@Test
	public void key() {
		assertEquals("orrery", ProgramHost.keyFor("#define FEED orrery\n", 350));
		assertEquals("shader7", ProgramHost.keyFor("void main(){}", 7));
	}

	@Test
	public void wrapperArgs() {
		List<String> a = ProgramHost.wrapperArgs("/system/bin/sh", "/system/bin/setsid", "/t/sh",
				new File("/p/x.pid"), "run me");
		assertEquals(List.of("/system/bin/sh", "-c", ProgramHost.WRAPPER, ProgramHost.MARKER, "/p/x.pid",
				"/system/bin/setsid", "/t/sh", "run me"), a);
	}

	@Test
	public void pidFile() throws Exception {
		File f = tmp.newFile("x.pid");
		Files.write(f.toPath(), "123 456\n".getBytes(StandardCharsets.US_ASCII));
		assertArrayEquals(new int[]{123, 456}, ProgramHost.readPids(f));
		Files.write(f.toPath(), "123\n".getBytes(StandardCharsets.US_ASCII));
		assertNull(ProgramHost.readPids(f));
		Files.write(f.toPath(), "1 456\n".getBytes(StandardCharsets.US_ASCII));
		assertNull(ProgramHost.readPids(f));
		assertNull(ProgramHost.readPids(new File(tmp.getRoot(), "missing.pid")));
	}
}
