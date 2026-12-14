package com.milan.music.play

import android.content.Context
import androidx.media3.common.MediaMetadata
import com.milan.music.data.model.Track
import com.milan.music.ui.text.albumArtistText
import com.milan.music.ui.text.albumText
import com.milan.music.ui.text.artistText
import com.milan.music.ui.text.titleText

/**
 * 一条队列项的元数据。
 *
 * 放在这里而不是服务里：队列由 [PlayerController] 建，系统控件由
 * [PlaybackService] 维护，两边都要同一份标题/艺人/封面规则。原来只有服务侧构造，
 * 因为只有"控制器经会话下发队列"这条路径会用到；现在队列直接落到进程级播放器上，
 * 构造也得在播放器一侧完成。
 *
 * 标题等文本全部走 `ui.text` 的同一套取词与回落规则，保证列表、播放页、通知栏、
 * 锁屏和车机上写的是同一行字。
 */
internal fun Track.toMediaMetadata(context: Context): MediaMetadata = MediaMetadata.Builder()
    .setTitle(titleText(context))
    .setArtist(artistText(context))
    .setAlbumTitle(albumText(context))
    // Album artist is what Android Auto groups by; artist alone merges compilations
    // into whichever performer the file names first. Blank falls back to `artist`.
    .setAlbumArtist(albumArtistText(context))
    .setArtworkUri(uri)
    .setDurationMs(duration)
    // Zero is MediaStore's "column missing", not a real value. Passing it through
    // would put "track 0" and "year 0" into the system UI and Auto's sort keys.
    .setTrackNumber(trackNumber.takeIf { it > 0 })
    .setReleaseYear(year.takeIf { it > 0 })
    // These items are queue entries, not containers. Stating it explicitly
    // matters when a library browser is the one asking: its items carried
    // isPlayable=true, and replacing the whole metadata object would otherwise
    // reset the flag to its false default.
    .setIsPlayable(true)
    .setIsBrowsable(false)
    .build()
