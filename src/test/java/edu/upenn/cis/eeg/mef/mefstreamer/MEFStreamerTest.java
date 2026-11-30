package edu.upenn.cis.eeg.mef.mefstreamer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

import org.junit.Test;

import edu.upenn.cis.db.mefview.services.TimeSeriesPage;
import edu.upenn.cis.thirdparty.RED.HeaderOfRED;

/**
 * Tests that MEFStreamer refuses anything that isn't MEF2.
 *
 * The header fields live at fixed offsets, so a file in another format parses
 * without complaint into meaningless values and streams out as plausible
 * samples. Nothing downstream re-checks, which makes the constructor the last
 * cheap place to catch it.
 */
public class MEFStreamerTest {

	/** A 1024-byte MEF header with the version bytes set to whatever we want. */
	private static byte[] headerWithVersion(int major, int minor) {
		MefHeader2 header = new MefHeader2();
		header.setHeaderVersionMajor(major);
		header.setHeaderVersionMinor(minor);
		header.setSamplingFrequency(512.0);
		return header.serialize();
	}

	private static MEFStreamer open(byte[] header) throws IOException {
		return new MEFStreamer(new ByteArrayInputStream(header), false);
	}

	@Test
	public void acceptsMef2() throws IOException {
		MEFStreamer streamer = open(headerWithVersion(2, 1));

		assertEquals(2, streamer.getMEFHeader().getHeaderVersionMajor());
	}

	@Test
	public void rejectsMef3() {
		try {
			open(headerWithVersion(3, 0));
			fail("expected MEF3 to be rejected");
		} catch (IOException expected) {
			assertTrue("message should name the version found: " + expected.getMessage(),
					expected.getMessage().contains("3.0"));
			assertTrue("message should say what is supported: " + expected.getMessage(),
					expected.getMessage().contains("MEF2"));
		}
	}

	@Test
	public void rejectsMef1() {
		// MefHeader2 still carries branches for the pre-2.0 field ordering, but
		// they have no fixture and the RED block decode was never checked against
		// MEF1. Refusing beats emitting samples nobody has verified.
		try {
			open(headerWithVersion(1, 0));
			fail("expected MEF1 to be rejected");
		} catch (IOException expected) {
			assertTrue(expected.getMessage().contains("1.0"));
		}
	}

	@Test
	public void rejectsAFileThatIsNotMefAtAll() {
		// Zeroed bytes read as major version 0 -- the shape of a wrong file
		// pointed at this thing by mistake.
		try {
			open(new byte[1024]);
			fail("expected a non-MEF file to be rejected");
		} catch (IOException expected) {
			assertTrue(expected.getMessage().contains("Unsupported MEF version"));
		}
	}

	/**
	 * One block as it sits in a file: a RED header naming its start time and
	 * sample count, then a payload of the stated length. The payload is 0xFF
	 * filler that is not valid RED data, so a test that passes proves the
	 * scan never tried to decode it.
	 */
	private static byte[] block(long startUs, int samples, int payloadBytes) {
		ByteBuffer buf = ByteBuffer.allocate(HeaderOfRED.BYTES + payloadBytes)
				.order(ByteOrder.LITTLE_ENDIAN);
		buf.putInt(4, payloadBytes);
		buf.putLong(8, startUs);
		buf.putInt(20, samples);
		for (int i = HeaderOfRED.BYTES; i < buf.capacity(); i++) {
			buf.put(i, (byte) 0xFF);
		}
		return buf.array();
	}

	private static byte[] fileOf(byte[]... blocks) throws IOException {
		MefHeader2 header = new MefHeader2();
		header.setHeaderVersionMajor(2);
		header.setHeaderVersionMinor(1);
		header.setSamplingFrequency(500.0);
		header.setNumberOfIndexEntries(blocks.length);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.write(header.serialize());
		for (byte[] block : blocks) {
			out.write(block);
		}
		return out.toByteArray();
	}

	@Test
	public void scanReadsBlockHeadersAndSkipsTheSamples() throws IOException {
		byte[] file = fileOf(
				block(1_000_000L, 100, 37),
				block(1_200_000L, 250, 0),
				block(9_000_000L, 7, 4096));

		MEFStreamer streamer = new MEFStreamer(new ByteArrayInputStream(file), false);
		List<TimeSeriesPage> pages = streamer.getNextBlocks(10);

		assertEquals(3, pages.size());
		assertEquals(1_000_000L, pages.get(0).timeStart);
		assertEquals(100, pages.get(0).sampleCount);
		assertEquals(0, pages.get(0).values.length);
		// 100 samples at 500 Hz is 200 ms.
		assertEquals(1_200_000L, pages.get(0).timeEnd);
		assertEquals(1_200_000L, pages.get(1).timeStart);
		assertEquals(250, pages.get(1).sampleCount);
		assertEquals(9_000_000L, pages.get(2).timeStart);
		assertEquals(7, pages.get(2).sampleCount);
		assertTrue(streamer.getNextBlocks(10).isEmpty());
	}

	@Test
	public void scanFailsOnAFileCutShort() throws IOException {
		// The header promises two blocks; the second one's payload is missing
		// its last bytes. Skipping must not run off the end without noticing.
		byte[] whole = fileOf(block(0L, 10, 64), block(20_000L, 10, 64));
		byte[] cut = java.util.Arrays.copyOf(whole, whole.length - 5);

		MEFStreamer streamer = new MEFStreamer(new ByteArrayInputStream(cut), false);
		try {
			streamer.getNextBlocks(10);
			fail("expected a truncated file to fail the scan");
		} catch (EOFException expected) {
			// what a full decode of the same file does
		}
	}
}
