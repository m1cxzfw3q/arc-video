/*******************************************************************************
 * Copyright 2014 See AUTHORS file.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 ******************************************************************************/

package arc.video;

import android.annotation.SuppressLint;
import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.graphics.SurfaceTexture;
import android.graphics.SurfaceTexture.OnFrameAvailableListener;
import android.media.MediaPlayer;
import android.media.MediaPlayer.OnErrorListener;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import arc.Files.FileType;
import arc.Core;
import arc.backend.android.AndroidApplication;
import arc.files.Fi;
import arc.graphics.GL20;
import arc.graphics.Pixmap;
import arc.graphics.Texture;
import arc.graphics.gl.FrameBuffer;
import arc.graphics.gl.ImmediateModeRenderer20;
import arc.graphics.gl.Shader;
import arc.math.Mat;
import arc.util.Buffers;
import arc.util.Log;
import arc.util.Nullable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.IntBuffer;

/** Android implementation of the VideoPlayer class.
 *
 * @author Rob Bogie &lt;rob.bogie@codepoke.net&gt; */
public class VideoPlayerAndroid extends AbstractVideoPlayer implements VideoPlayer, OnFrameAvailableListener {
	// GLES 2.0 版本
	static final String vertexShaderES2 =
			"""
            attribute highp vec4 a_position;
            attribute highp vec2 a_texCoord0;
            uniform highp mat4 u_projModelView;
            varying highp vec2 v_texCoord0;
            void main() {
                gl_Position = u_projModelView * a_position;
                v_texCoord0 = a_texCoord0;
            }
            """;

	static final String fragmentShaderES2 =
			"""
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES u_sampler0;
            varying highp vec2 v_texCoord0;
            void main() {
                gl_FragColor = texture2D(u_sampler0, v_texCoord0);
            }
            """;

	// GLES 3.0 版本
	static final String vertexShaderES3 =
			"""
            in highp vec4 a_position;
            in highp vec2 a_texCoord0;
            uniform highp mat4 u_projModelView;
            out highp vec2 v_texCoord0;
            void main() {
                gl_Position = u_projModelView * a_position;
                v_texCoord0 = a_texCoord0;
            }
            """;

	static final String fragmentShaderES3 =
			"""
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES u_sampler0;
            in highp vec2 v_texCoord0;
            void main() {
                fragColor = texture(u_sampler0, v_texCoord0);
            }
            """;

	private void setupStep () {
		if (stopped || setupRenderer()) return;
		queueSetupStep();
	}

	private boolean setupRenderer () {
		if (surface != null) return true;
		if (renderer == null) {
			boolean es3 = Core.gl30 != null;
			shader = new Shader(es3 ? vertexShaderES3 : vertexShaderES2, es3 ? fragmentShaderES3 : fragmentShaderES2);
			renderer = new ImmediateModeRenderer20(4, false, false, 1, shader);
			transform = new Mat().setOrtho(0, 0, 1, 1);
		} else if (initialized) {
			videoTexture.setOnFrameAvailableListener(this);
			surface = new Surface(videoTexture);
			player.setSurface(surface);
		}
		return false;
	}

	private void queueSetupStep () {
		Core.app.post(this::setupStep);
	}

	private Shader shader;
	private Mat transform;
	private IntBuffer textureBuffer;
	private SurfaceTexture videoTexture;
	private Surface surface;
	private FrameBuffer fbo;
	private Texture frame;
	private ImmediateModeRenderer20 renderer;

	private MediaPlayer player;
	private volatile boolean initialized = false;
	private boolean prepared = false;
	private boolean stopped = false;
	private boolean playRequested = false;
	private volatile boolean frameAvailable = false;
	/** If the external should be drawn to the fbo and make it available thru {@link #getTexture()} */
	public boolean renderToFbo = true;

	VideoSizeListener sizeListener;
	CompletionListener completionListener;

	private boolean currentLooping = false;
	private float currentVolume = 1.0f;

	/** Used for sending mediaplayer tasks to the Main Looper */
	private static Handler handler;

	public VideoPlayerAndroid () {
		initializeMediaPlayer();
		queueSetupStep();
	}

	private void initializeMediaPlayer () {
		if (handler == null) handler = new Handler(Looper.getMainLooper());

		Core.app.post( () -> {
			textureBuffer = Buffers.newIntBuffer(1);
			GLES20.glGenTextures(1, textureBuffer);
			final int textureID = textureBuffer.get(0);

			Core.gl.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureID);

			handler.post( () -> {
				player = new MediaPlayer();
				videoTexture = new SurfaceTexture(textureID);
				initialized = true;
			});
		});
	}

	private void playInternal (final Fi file) {
		prepared = false;
		frame = null;
		stopped = false;

		// If we haven't finished loading the media player yet, wait without blocking.
		if (!initialized) {
			Core.app.post( () -> {
				if (stopped) return;
				playInternal(file);
			});
			return;
		}

		player.reset();

		player.setOnPreparedListener(mp -> {
			if (sizeListener != null) {
				sizeListener.onVideoSize(mp.getVideoWidth(), mp.getVideoHeight());
			}

			Core.app.post( () -> {
				if (fbo != null && (fbo.getWidth() != player.getVideoWidth() || fbo.getHeight() != player.getVideoHeight())) {
					fbo.dispose();
					fbo = null;
				}
				if (fbo == null) {
					fbo = new FrameBuffer(player.getVideoWidth(), player.getVideoHeight(), false);
				}
				prepared = true;
				player.setVolume(currentVolume, currentVolume);
				player.setLooping(currentLooping);
				if (playRequested) {
					player.start();
				}
			});
		});
		player.setOnErrorListener(new OnErrorListener() {
			@SuppressLint("DefaultLocale")
			@Override
			public boolean onError (MediaPlayer mp, int what, int extra) {
				Log.err("[arc-video] " + String.format("Error occurred: %d, %d\n", what, extra));
				return false;
			}
		});

		player.setOnCompletionListener(mp -> {
			if (isLooping()) return;
			if (completionListener != null) {
				completionListener.onCompletionListener(file);
			}
		});

		try {
			if (file.type() == FileType.classpath || (file.type() == FileType.internal && !file.file().exists())) {
				AssetManager assets = ((AndroidApplication)Core.app).getAssets();
				AssetFileDescriptor descriptor = assets.openFd(file.path());
				player.setDataSource(descriptor.getFileDescriptor(), descriptor.getStartOffset(), descriptor.getLength());
				descriptor.close();
			} else {
				player.setDataSource(file.file().getAbsolutePath());
			}
			player.prepareAsync();
		} catch (IOException e) {
			Log.err("[arc-video] Error loading video file: " + file.path(), e);
		}
	}

	@Override
	public boolean load (Fi file) throws FileNotFoundException {
		if (!file.exists()) {
			throw new FileNotFoundException("Could not find file: " + file.path());
		}

		playInternal(file);
		return true;
	}

	@Override
	public void play () {
		if (prepared) {
			player.start();
		}
		playRequested = true;
	}

	/** Get external texture directly without framebuffer
	 * @return texture handle to be used with external OES target, -1 if texture is not available */
	public int getTextureExternal () {
		if (prepared) {
			return textureBuffer.get(0);
		}
		return -1;
	}

	@Override
	public boolean update () {
		if (surface == null || !frameAvailable || (fbo == null && renderToFbo)) return false;
		frameAvailable = false;

		while (Core.gl.glGetError() != 0) {}
		Log.info("[arc] cleared");

		videoTexture.updateTexImage();
		Log.info("[arc] after updateTexImage err=" + Core.gl.glGetError());

		if (!renderToFbo) return true;

		fbo.begin();
		Log.info("[arc] after fbo.begin err=" + Core.gl.glGetError());

		Core.gl.glDisable(GL20.GL_DEPTH_TEST);
		Core.gl.glDisable(GL20.GL_CULL_FACE);
		Log.info("[arc] after disable err=" + Core.gl.glGetError());

		shader.bind();
		Log.info("[arc] after shader.bind err=" + Core.gl.glGetError());

		Core.gl.glActiveTexture(GL20.GL_TEXTURE0);
		Core.gl.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, getTextureExternal());
		Log.info("[arc] after bindTex err=" + Core.gl.glGetError());

		shader.setUniformi("u_sampler0", 0);
		Log.info("[arc] after uniform err=" + Core.gl.glGetError());

		renderer.begin(transform, GL20.GL_TRIANGLE_STRIP);
		Log.info("[arc] after renderer.begin err=" + Core.gl.glGetError());

		renderer.texCoord(0, 0); renderer.vertex(0, 0, 0);
		renderer.texCoord(1, 0); renderer.vertex(1, 0, 0);
		renderer.texCoord(0, 1); renderer.vertex(0, 1, 0);
		renderer.texCoord(1, 1); renderer.vertex(1, 1, 0);
		Log.info("[arc] after vertex emit err=" + Core.gl.glGetError());

		renderer.end();
		Log.info("[arc] after renderer.end err=" + Core.gl.glGetError());

		fbo.end();
		Log.info("[arc] after fbo.end err=" + Core.gl.glGetError());

		Texture texture = fbo.getTexture();
		if (frame != texture) {
			frame = texture;
			frame.setFilter(minFilter, magFilter);
		}

		return true;
	}

	@Override
	@Nullable
	public Texture getTexture () {
		return frame;
	}

	/** For android, this will return whether the prepareAsync method of the android MediaPlayer is done with preparing.
	 *
	 * @return whether the buffer is filled. */
	@Override
	public boolean isBuffered () {
		return prepared;
	}

	@Override
	public void stop () {
		if (player != null && isPlaying()) {
			player.stop();
			player.reset();
		}
		stopped = true;
		prepared = false;
	}

	@Override
	public void onFrameAvailable (SurfaceTexture surfaceTexture) {
		frameAvailable = true;
	}

	@Override
	public void pause () {
		// If it is running
		if (isPlaying()) {
			player.pause();
		}
		playRequested = false;
	}

	@Override
	public void resume () {
		play();
	}

	@Override
	public void dispose () {
		stop();
		surface = null;
		handler.post( () -> {
			player.release();
			player = null;
		});

		if (videoTexture != null) {
			videoTexture.detachFromGLContext();
			GLES20.glDeleteTextures(1, textureBuffer);
		}

		if (fbo != null) fbo.dispose();
		fbo = null;
		frame = null;
		if (renderer != null) {
			renderer.dispose();
			shader.dispose();
		}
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
		if (!prepared) {
			return 0;
		}
		return player.getVideoWidth();
	}

	@Override
	public int getVideoHeight () {
		if (!prepared) {
			return 0;
		}
		return player.getVideoHeight();
	}

	@Override
	public boolean isPlaying () {
		if (!prepared) {
			return false;
		}
		return player.isPlaying();
	}

	@Override
	public void setVolume (float volume) {
		currentVolume = volume;
		if (prepared) {
			player.setVolume(volume, volume);
		}
	}

	@Override
	public float getVolume () {
		return currentVolume;
	}

	@Override
	public void setLooping (boolean looping) {
		currentLooping = looping;
		if (prepared) {
			player.setLooping(looping);
		}
	}

	@Override
	public boolean isLooping () {
		return currentLooping;
	}

	@Override
	public int getCurrentTimestamp () {
		if (!prepared) {
			return 0;
		}
		return player.getCurrentPosition();
	}
}
