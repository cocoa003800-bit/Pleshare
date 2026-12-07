package dev.local.sharebridge;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import dev.local.sharebridge.core.Chime;

/**
 * Transfer sounds: music box when this phone finished sending, dewdrops when a file arrived.
 * Silent on vibrate/silent ringer or when transfer sounds are turned off.
 */
final class Sounds {
    private Sounds() {}

    private static short[] sent, received;

    static void sent(Context c) {
        if (!enabled(c)) return;
        synchronized (Sounds.class) {
            if (sent == null) sent = Chime.sent();
        }
        play(sent);
    }

    static void received(Context c) {
        if (!enabled(c)) return;
        synchronized (Sounds.class) {
            if (received == null) received = Chime.received();
        }
        play(received);
    }

    private static boolean enabled(Context c) {
        if (!Prefs.sounds(c)) return false;
        AudioManager am = c.getSystemService(AudioManager.class);
        return am == null || am.getRingerMode() == AudioManager.RINGER_MODE_NORMAL;
    }

    private static void play(short[] pcm) {
        new Thread(() -> {
            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(Chime.RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.length * 2)
                    .build();
            try {
                track.write(pcm, 0, pcm.length);
                track.play();
                Thread.sleep(pcm.length * 1000L / Chime.RATE + 100);
            } catch (Exception ignored) {
            } finally {
                track.release();
            }
        }, "chime").start();
    }
}
