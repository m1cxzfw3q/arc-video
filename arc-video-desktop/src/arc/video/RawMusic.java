package arc.video;

import java.io.*;
import java.nio.ByteBuffer;

import arc.audio.Music;
import arc.files.Fi;

/** The RawMusic class extends Music, and retrieves its audio from a VideoDecoder instance.
 *
 * <p>Arc's Music is SoLoud-backed and has no streaming read() callback; the only way to feed
 * custom audio is {@link Music#load(byte[])}, which expects a complete WAV stream. Therefore
 * this class accumulates PCM blocks produced by the VideoDecoder while the video plays, and
 * pushes the finished stream into SoLoud via {@link #finish()}.
 *
 * <p>Native behaviour this class relies on (see VideoDecoder.cpp):
 * <ul>
 *   <li>{@code updateAudioBuffer()} always fills the entire {@code audioBuffer} (1024 bytes).</li>
 *   <li>The buffer contains interleaved stereo 16-bit PCM, regardless of the source layout.</li>
 * </ul>
 *
 * @author m1cxzfw3q <mcxzfwq@outlook.com> and DeepSeek */
class RawMusic extends Music {
	VideoDecoder decoder;
	VideoDecoder.VideoDecoderBuffers buffers;
	ByteBuffer audioBuffer;

	/** Accumulated 16-bit stereo PCM. */
	final ByteArrayOutputStream pcm = new ByteArrayOutputStream(1 << 16);

	final int channels;
	final int sampleRate;
	final int blockAlign;   // channels * 2

	boolean finished;

	public RawMusic (VideoDecoder decoder, VideoDecoder.VideoDecoderBuffers buffers) {
		this.decoder = decoder;
		this.buffers = buffers;
		this.audioBuffer = buffers.getAudioBuffer();
		this.sampleRate = buffers.getAudioSampleRate();
		// Native side resamples everything to stereo, so use 2 channels for the WAV header.
		// (getAudioChannels() reports the *source* layout, which may be 6 or 1.)
		this.channels = 2;
		this.blockAlign = channels * 2;
	}

	/** Length in seconds of the accumulated PCM. */
	public double accumulatedSeconds () {
		return pcm.size() / (double)(sampleRate * blockAlign);
	}

	/** Bytes of PCM accumulated so far. */
	public int pcmBytes () {
		return pcm.size();
	}

	/** Pull one block (1024 bytes) from the decoder into the accumulator.
	 *  Calls {@code decoder.updateAudioBuffer()} which will block until a full block is ready. */
	public void append () {
		if (finished || decoder == null || audioBuffer == null) return;

		decoder.updateAudioBuffer();

		// native side writes directly into audioBuffer; its Java position stays at 0.
		ByteBuffer view = audioBuffer.duplicate();
		view.clear();                    // position=0, limit=capacity
		int n = view.remaining();
		if (n <= 0) return;

		byte[] chunk = new byte[n];
		view.get(chunk, 0, n);
		pcm.write(chunk, 0, n);
	}

	/** Keep pulling blocks until the accumulated PCM reaches {@code targetSeconds}.
	 *
	 *  <p>Typical use from the video player, once per rendered frame:
	 *  <pre>
	 *      // keep audio roughly in sync with the timeline
	 *      music.appendUntil(decoder.getCurrentFrameTimestamp());
	 *  </pre>
	 *  Each native block is ~5.8ms at 44100Hz stereo, so a 30fps video needs
	 *  ~6 calls per frame; this method handles that automatically. */
	public void appendUntil (double targetSeconds) {
		while (accumulatedSeconds() < targetSeconds) {
			int before = pcm.size();
			append();
			if (pcm.size() == before) break;  // decoder stalled or ended
		}
	}

	/** Wrap accumulated PCM into a WAV container and load it into SoLoud.
	 *  Idempotent; subsequent calls are ignored. */
	public void finish () throws Exception {
		if (finished) return;
		finished = true;
		if (pcm.size() == 0) return;
		load(writeWav(pcm.toByteArray(), sampleRate, channels));
	}

	@Override
	public void dispose () {
		super.dispose();
		decoder = null;
		buffers = null;
		audioBuffer = null;
		pcm.reset();
	}

	/** 把累积的 PCM 流式写成一份标准 WAV 文件。写完即可丢弃本实例。 */
	void writeWavTo (Fi file) throws IOException {
		if (pcm.size() == 0) return;
		try (OutputStream raw = file.write(false);
			 DataOutputStream os = new DataOutputStream(new BufferedOutputStream(raw, 1 << 16))) {
			writeWavHeader(os, pcm.size(), sampleRate, channels);
			pcm.writeTo(os);
			os.flush();
		}
	}

	private static void writeWavHeader (DataOutputStream os, int dataSize, int sampleRate, int channels)
			throws IOException {
		int blockAlign = channels * 2, byteRate = sampleRate * blockAlign, riffSize = 36 + dataSize;
		os.writeBytes("RIFF");
		os.writeInt(Integer.reverseBytes(riffSize));
		os.writeBytes("WAVE");
		os.writeBytes("fmt ");
		os.writeInt(Integer.reverseBytes(16));
		os.writeShort(Short.reverseBytes((short) 1));
		os.writeShort(Short.reverseBytes((short) channels));
		os.writeInt(Integer.reverseBytes(sampleRate));
		os.writeInt(Integer.reverseBytes(byteRate));
		os.writeShort(Short.reverseBytes((short) blockAlign));
		os.writeShort(Short.reverseBytes((short) 16));
		os.writeBytes("data");
		os.writeInt(Integer.reverseBytes(dataSize));
	}

	/** 内存版 writeWav 保留，内部复用同一个 header。 */
	static byte[] writeWav (byte[] pcm, int sampleRate, int channels) {
		if (pcm == null) pcm = new byte[0];
		int dataSize = pcm.length;
		try (ByteArrayOutputStream out = new ByteArrayOutputStream(44 + dataSize);
			 DataOutputStream os = new DataOutputStream(out)) {
			writeWavHeader(os, dataSize, sampleRate, channels);
			os.write(pcm);
			os.flush();
			return out.toByteArray();
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	/** 中止预解码；之后 append / appendIfAvailable / finish 全部变为 no-op。 */
	public void abort () {
		finished = true;
	}

	/** Pull one audio block only if more data is available.
	 *  @return false once the native decoder has finished its audio stream. */
	public boolean appendIfAvailable () {
		if (finished || decoder == null || audioBuffer == null) return false;
		if (decoder.isAudioOutputEnded()) return false;
		append();
		return true;
	}
}