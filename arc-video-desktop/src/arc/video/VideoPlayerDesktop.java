package arc.video;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

import arc.Core;
import arc.audio.Music;
import arc.files.Fi;
import arc.graphics.GL20;
import arc.graphics.Texture;
import arc.util.Log;
import arc.util.Nullable;
import arc.video.VideoDecoder.VideoDecoderBuffers;

/** Desktop implementation of the VideoPlayer
 *
 * @author Rob Bogie rob.bogie@codepoke.net */
public class VideoPlayerDesktop extends AbstractVideoPlayer {
	VideoDecoder decoder;
	Texture texture;
	Music audio;                  // 播放器本身；不再是 RawMusic
	RawMusic audioExtractor;      // 仅 worker 中短暂使用

	Fi cachedAudioFile;           // 缓存 WAV（跟 currentFile 绑定）
	Fi pendingAudioFile;          // worker 完成后由主线程消费

	private float userVolume = 1f;  // 解决"音频未创建时 getVolume() 返回 0"的隐患

	private static final String AUDIO_CACHE_PREFIX = "arc-video-audio-";
	private static final long   MIN_VALID_WAV      = 44;
	long startTime = 0;
	long lastFrameID = 0;
	float targetPosition = 0;

	boolean paused = false;
	boolean looping = false;
	boolean isFirstFrame = true;

	int currentVideoWidth, currentVideoHeight;
	int videoBufferWidth;
	VideoSizeListener sizeListener;
	CompletionListener completionListener;
	Fi currentFile;

	boolean playing = false;

	// === 异步音频预解码 ===
	private volatile boolean audioReady = false;
	private volatile boolean audioDecodeAborted = false;
	private Thread audioDecodeThread;

	// === 时钟选择 ===
	/** true: 用 audio.getPosition() 驱动 targetPosition；false: 用 deltaTime 累加。 */
	private boolean useAudioClock = false;
	/** 音频是否曾经开始过（用于区分"刚就绪"和"已降级"）。 */
	private boolean audioStarted = false;
	private float lastAudioPosition = 0;
	private long lastAudioProgressNanos = 0;

	private static final int AUDIO_PREDECODE_BLOCK_LIMIT = 400_000; // ~30 min @44.1k stereo 的安全上限
	private static final long AUDIO_STALL_THRESHOLD_NANOS = 200_000_000L; // 200ms
	private static final long AUDIO_CACHE_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000; // 7 天
	private static boolean cacheSwept = false;
	/** worker 里创建好、等待主线程认领的 Music 实例。 */
	private volatile Music pendingAudio;

	private RandomAccessFile randomAccessFile;   // 优先使用（支持 seek）
	private FileChannel fileChannel;             // 真实 FileChannel 才能 seek
	private InputStream inputStream;             // 仅降级路径使用（无 seek）

	// ffmpeg 的 whence 常量（与 C 侧定义一致）
	private static final int SEEK_SET      = 0;
	private static final int SEEK_CUR      = 1;
	private static final int SEEK_END      = 2;
	private static final int AVSEEK_SIZE   = 0x10000;
	private static final int AVSEEK_FORCE  = 0x20000;

	public VideoPlayerDesktop() {
	}

	/** 扫一遍 cache 目录，删掉超过 maxAge 的旧 WAV。当前 cachedAudioFile 保留。 */
	private void cleanupStaleAudioCache () {
		Fi dir = Core.files.cache("");
		if (dir == null || !dir.exists() || !dir.isDirectory()) return;

		long now = System.currentTimeMillis();
		Fi[] entries = dir.list();
		if (entries == null) return;

		int deleted = 0;
		for (Fi f : entries) {
			String name = f.name();
			if (name == null || !name.startsWith(AUDIO_CACHE_PREFIX) || !name.endsWith(".wav")) continue;
			if (cachedAudioFile != null && f.path().equals(cachedAudioFile.path())) continue;
			if (now - f.lastModified() > AUDIO_CACHE_MAX_AGE_MS) {
				if (f.delete()) deleted++;
				else Log.warn("[arc-video] Failed to delete stale audio cache: " + f.path());
			}
		}
		if (deleted > 0) Log.debug("[arc-video] Swept " + deleted + " stale audio cache file(s).");
	}

	/** 在 worker 线程里 Music.create 一个 WAV 文件；完成后通过 pendingAudio 交给主线程。 */
	private void loadAudioAsync (Fi wavFile) {
		audioReady = false;
		audioStarted = false;
		useAudioClock = false;
		audioDecodeAborted = false;

		audioDecodeThread = new Thread(() -> {
			try {
				Music m = Music.create(wavFile);
				if (audioDecodeAborted) { m.dispose(); return; }
				m.setVolume(userVolume);
				pendingAudio = m;
				audioReady = true;
			} catch (Throwable t) {
				Log.err("[arc-video] Failed to load audio", t);
			}
		}, "arc-video-audio-load");
		audioDecodeThread.setDaemon(true);
		audioDecodeThread.start();
	}

	private RawMusic createMusic (VideoDecoder decoder, VideoDecoder.VideoDecoderBuffers buffers) {
		return new RawMusic(decoder, buffers);
	}

	private int getTextureWidth () {
		return videoBufferWidth;
	}

	private int getTextureHeight () {
		return currentVideoHeight;
	}

	@Override
	public boolean load (Fi file) throws FileNotFoundException {
		if (file == null) return false;
		if (!file.exists()) throw new FileNotFoundException("Could not find file: " + file.path());
		if (!FfMpeg.isLoaded()) FfMpeg.loadLibraries();

		if (!cacheSwept) { cacheSwept = true; cleanupStaleAudioCache(); }

		// 切换视频源时清掉旧缓存
		if (currentFile == null || !currentFile.path().equals(file.path())) {
			deleteCachedAudio();
		}

		if (decoder != null) stop();
		VideoDecoder.setDebug(false);

		currentFile = file;

		// 优先走 RandomAccessFile —— 只有它的 FileChannel 才支持 position()/size()/seek
		try {
			java.io.File underlying = file.file();
			if (underlying == null || !underlying.exists()) {
				Fi tmp = Core.files.cache("arc-video-src-" + file.name());
				if (!tmp.exists() || tmp.length() != file.length()) {
					file.copyTo(tmp);
				}
				underlying = tmp.file();
			}
			randomAccessFile = new RandomAccessFile(underlying, "r");
			fileChannel = randomAccessFile.getChannel();
		} catch (IOException e) {
			Log.err("[arc-video] Error opening video file", e);
			return false;
		}
		isFirstFrame = true;
		decoder = new VideoDecoder();

		VideoDecoderBuffers buffers;
		try {
			buffers = decoder.loadStream(new VideoDecoder.VideoFileReader() {
				@Override
				public int fillBuffer(ByteBuffer buffer) { return readFileContents(buffer); }
				@Override
				public long seek(long offset, int whence) { return seekFileContents(offset, whence); }
			});
			if (buffers == null) return false;

			if (buffers.getAudioBuffer() != null) {
				if (audio != null) { audio.stop(); audio.dispose(); audio = null; }
				if (pendingAudio != null) { pendingAudio.dispose(); pendingAudio = null; }

				if (cachedAudioFile != null && cachedAudioFile.exists()
						&& cachedAudioFile.length() > MIN_VALID_WAV) {
					loadAudioAsync(cachedAudioFile);
					Log.debug("[arc-video] Reusing cached audio: " + cachedAudioFile.name());
				} else {
					startAudioPreDecode(buffers);
				}
			} else {
				audioReady = false;
				audioStarted = false;
				useAudioClock = false;
			}

			currentVideoWidth = buffers.getVideoWidth();
			currentVideoHeight = buffers.getVideoHeight();
			videoBufferWidth = buffers.getVideoBufferWidth();
			if (texture != null && (texture.width != getTextureWidth() || texture.height != getTextureHeight())) {
				texture.dispose();
				texture = null;
			}
		} catch (Exception e) {
			Log.err("[arc-video] Error loading video", e);
			return false;
		}

		if (sizeListener != null) sizeListener.onVideoSize(currentVideoWidth, currentVideoHeight);
		return true;
	}

	private void startAudioPreDecode (VideoDecoder.VideoDecoderBuffers buffers) {
		String key = Integer.toHexString(Math.abs(currentFile.path().hashCode()));
		cachedAudioFile = Core.files.cache(AUDIO_CACHE_PREFIX + key + ".wav");
		if (cachedAudioFile.exists()) cachedAudioFile.delete();
		pendingAudioFile = cachedAudioFile;

		audioReady = false;
		audioStarted = false;
		useAudioClock = false;
		audioDecodeAborted = false;

		final RawMusic extractor = createMusic(decoder, buffers);
		audioExtractor = extractor;
		final Fi out = cachedAudioFile;

		audioDecodeThread = new Thread(() -> {
			try {
				int blocks = 0;
				while (!audioDecodeAborted && extractor.appendIfAvailable()) {
					if (++blocks >= AUDIO_PREDECODE_BLOCK_LIMIT) {
						Log.warn("[arc-video] Audio pre-decode hit cap, truncating.");
						break;
					}
				}
				if (audioDecodeAborted) return;

				extractor.writeWavTo(out);
				if (audioDecodeAborted) { out.delete(); return; }

				// 关键：worker 继续负责 Music.create，主线程完全不阻塞
				Music m = Music.create(out);
				if (audioDecodeAborted) { m.dispose(); return; }
				m.setVolume(userVolume);

				pendingAudio = m;
				audioReady = true;
				Log.debug("[arc-video] Audio ready (" + out.length() + " bytes)");
			} catch (Throwable t) {
				Log.err("[arc-video] Audio pre-decode failed", t);
				if (out.exists()) out.delete();
			}
		}, "arc-video-audio-decode");
		audioDecodeThread.setDaemon(true);
		audioDecodeThread.start();
	}

	@Override
	public void play () {
		playing = true;
		if (paused) {
			paused = false;
			if (audioStarted && audio != null) {
				audio.pause(false);   // SoLoud resume
			}
		}
		if (!isFirstFrame && decoder.nextVideoFrame() == null) {
			resetVideo();
		}
	}

	/** Called by jni to fill in the file buffer.
	 *
	 * @param buffer The buffer that needs to be filled
	 * @return The amount that has been filled into the buffer. */
	private int readFileContents (ByteBuffer buffer) {
		try {
			buffer.rewind();
			return fileChannel != null
					? fileChannel.read(buffer)
					: inputStream.read(buffer.array(), 0, buffer.capacity()); // 降级分支
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	/** 供 JNI 调用的 ffmpeg 风格 seek。
	 *  @param offset 相对 whence 的偏移量
	 *  @param whence SEEK_SET/CUR/END，可叠加 AVSEEK_FORCE；或 AVSEEK_SIZE
	 *  @return 新的绝对位置（字节），或 -1 表示失败 / 不支持 */
    private long seekFileContents (long offset, int whence) {
        if (fileChannel == null) return -1;

        try {
            int base = whence & ~0x20000;   // 清掉 AVSEEK_FORCE
            if (base == 0x10000) {          // AVSEEK_SIZE
                return fileChannel.size();
            }

            long pos;
            switch (base) {
                case 0:  // SEEK_SET
                    pos = offset;
                    break;
                case 1:  // SEEK_CUR
                    pos = fileChannel.position() + offset;
                    break;
                case 2:  // SEEK_END
                    pos = fileChannel.size() + offset;
                    break;
                default:
                    return -1;
            }

            if (pos < 0) return -1;
            fileChannel.position(pos);
            return fileChannel.position();   // 返回实际位置
        } catch (IOException e) {
            Log.err("[arc-video] Seek failed", e);
            return -1;
        }
    }

	@Override
	public boolean update () {
		if (decoder != null && (!paused || isFirstFrame) && playing) {
			if (!paused && startTime == 0) {
				startTime = System.currentTimeMillis();
				targetPosition = 0;
			}

			// 时钟推进
			long frameId = Core.graphics.getFrameId();
			if (frameId != lastFrameID) {
				lastFrameID = frameId;
				advanceClock();
			}

			// 音频就绪 → 启动音频时钟
			if (!paused && audioReady && !audioStarted) {
				startAudioClock();
			}

			boolean newFrame = false;
			float currentPosition = isFirstFrame ? -1 : (float)decoder.getCurrentFrameTimestamp();

			while (currentPosition <= targetPosition) {
				ByteBuffer videoData = decoder.nextVideoFrame();
				if (videoData != null) {
					float newPosition = (float)decoder.getCurrentFrameTimestamp();
					if (newPosition == currentPosition) {
						// A frame was repeated (not loaded fast enough)
						break;
					}
					currentPosition = newPosition;
					if (texture == null) {
						texture = new Texture(getTextureWidth(), getTextureHeight());
						texture.setFilter(minFilter, magFilter);
					}
					texture.bind();
					Core.gl.glTexImage2D(GL20.GL_TEXTURE_2D, 0, GL20.GL_RGB, getTextureWidth(), getTextureHeight(), 0, GL20.GL_RGB, GL20.GL_UNSIGNED_BYTE, videoData);
					newFrame = true;
				} else if (isFirstFrame) {
					return false;
				} else if (looping) {
					resetVideo();
					return false;
				} else {
					playing = false;
					if (completionListener != null) {
						completionListener.onCompletionListener(currentFile);
					}
					return false;
				}
			}

			isFirstFrame = false;
			return newFrame;
		}
		return false;
	}

	/** 每渲染帧推进一次：要么用音频位置，要么用 deltaTime；并在音频提前结束时自动降级。 */
	private void advanceClock () {
		if (useAudioClock && audio != null) {
			float pos = audio.getPosition();
			long now = System.nanoTime();
			long elapsed = now - lastAudioProgressNanos;

			// seek 失败保护：pos 明显小于上次位置 → 重新 seek 回去
			if (pos < lastAudioPosition - 0.1f) {
				float reSeek = lastAudioPosition;
				audio.setPosition(reSeek);
				lastAudioProgressNanos = now;
				return;   // 这帧放弃更新 targetPosition，下帧再看
			}

			boolean ended   = !paused && !audio.isPlaying() && elapsed > AUDIO_STALL_THRESHOLD_NANOS;
			boolean stalled = !paused && audio.isPlaying()
					&& pos <= lastAudioPosition
					&& elapsed > AUDIO_STALL_THRESHOLD_NANOS;

			if (ended || stalled) {
				Log.debug("[arc-video] Audio clock ended early; switching to wall clock.");
				useAudioClock = false;
			} else {
				targetPosition = pos;
				if (pos > lastAudioPosition) {
					lastAudioPosition = pos;
					lastAudioProgressNanos = now;
				}
				return;
			}
		}

		float delta = Core.graphics.getDeltaTime();
		if (delta < 0.25f) {
			targetPosition += delta;
		}
	}

	/** 首次启动音频：把 SoLoud 流 seek 到当前视频时间点，消除延迟期间的偏移。 */
	private void startAudioClock () {
		if (audio == null) {
			Music p = pendingAudio;
			if (p == null) return;
			audio = p;
			pendingAudio = null;
			audio.setVolume(userVolume);   // ← 补这行
		}

		float resumeAt = targetPosition;
		audio.play();
		if (resumeAt > 0.02f) audio.setPosition(resumeAt);

		// 用 resumeAt 初始化，而不是 getPosition()。
		// 原因：SoLoud play() 后立即 getPosition() 可能返回 0（voice 尚未真正启动），
		// 导致下一帧 advanceClock() 把 targetPosition 覆盖成 0，视频瞬间倒退。
		lastAudioPosition = resumeAt;
		lastAudioProgressNanos = System.nanoTime();
		audioStarted = true;
		useAudioClock = true;
	}

	private void resetVideo () {
		try {
			// NOTE: this just creates a new decoder instead of reusing the existing one.
			float volume = getVolume();
			load(currentFile);
			play();
			setVolume(volume);
		} catch (FileNotFoundException e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	@Nullable
	public Texture getTexture () {
		return texture;
	}

	/** Will return whether the buffer is filled. At the time of writing, the buffer used can store 10 frames of video. You can
	 * find the value in jni/VideoDecoder.h
	 *
	 * @return whether buffer is filled. */
	@Override
	public boolean isBuffered () {
		if (decoder != null) {
			return decoder.isBuffered();
		}
		return false;
	}

	@Override
	public void stop () {
		playing = false;
		useAudioClock = false;
		audioStarted = false;
		audioReady = false;
		audioDecodeAborted = true;

		if (audioDecodeThread != null) {
			try { audioDecodeThread.join(1000); } catch (InterruptedException ignored) {}
			audioDecodeThread = null;
		}
		audioExtractor = null;

		if (audio != null) { audio.stop(); audio.dispose(); audio = null; }
		if (pendingAudio != null) { pendingAudio.dispose(); pendingAudio = null; }
		if (decoder != null) { decoder.dispose(); decoder = null; }
		if (randomAccessFile != null) {
			try { randomAccessFile.close(); } catch (IOException e) { Log.err(e); }
			randomAccessFile = null;
		}
		fileChannel = null;   // FileChannel 随 RAF.close() 一起关

		if (inputStream != null) {
			try { inputStream.close(); } catch (IOException e) { Log.err(e); }
			inputStream = null;
		}

		pendingAudioFile = null;
		startTime = 0;
		isFirstFrame = true;
		// 注意：cachedAudioFile 保留 —— resetVideo 依赖它
	}

	@Override
	public void pause () {
		if (!paused) {
			paused = true;
			if (audioStarted && audio != null) {
				audio.pause(true);
			}
		}
	}

	@Override
	public void resume () {
		if (decoder != null) play();
	}

	@Override
	public void dispose () {
		stop();
		deleteCachedAudio();
		if (texture != null) { texture.dispose(); texture = null; }
	}

	private void deleteCachedAudio () {
		if (cachedAudioFile != null && cachedAudioFile.exists()) cachedAudioFile.delete();
		cachedAudioFile = null;
		pendingAudioFile = null;
	}

	@Override
	public void setOnVideoSizeListener (VideoSizeListener listener) {
		sizeListener = listener;
	}

	@Override
	public void setOnCompletionListener (CompletionListener listener) {
		completionListener = listener;
	}

	@Override
	public int getVideoWidth () {
		return currentVideoWidth;
	}

	@Override
	public int getVideoHeight () {
		return currentVideoHeight;
	}

	@Override
	public boolean isPlaying () {
		return playing && !paused;
	}

	@Override
	public void setVolume (float volume) {
		userVolume = volume;
		if (audio != null) audio.setVolume(volume);
	}

	@Override
	public float getVolume () {
		return userVolume;   // 不再依赖 audio 存在
	}

	@Override
	public void setLooping (boolean looping) {
		this.looping = looping;
	}

	@Override
	public boolean isLooping () {
		return looping;
	}

	@Override
	public int getCurrentTimestamp () {
		return (int)(decoder.getCurrentFrameTimestamp() * 1000);
	}
}
