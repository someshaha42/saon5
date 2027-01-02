package com.example.ui.icons

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.FormatAlignLeft
import androidx.compose.material.icons.automirrored.rounded.FormatAlignRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.AutoFixOff
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.Colorize
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Flare
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.FormatAlignCenter
import androidx.compose.material.icons.rounded.FormatBold
import androidx.compose.material.icons.rounded.FormatColorFill
import androidx.compose.material.icons.rounded.FormatItalic
import androidx.compose.material.icons.rounded.FormatUnderlined
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.InvertColors
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.OpenWith
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Slideshow
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Straighten
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.Vignette
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * Single centralized source-code Icon Registry for S5 Editor.
 *
 * Want to change ANY icon in ANY component? Edit the single matching line here —
 * every screen and tool referencing `AppIcons.<Component>.<icon>` updates automatically.
 * You can swap any Material [ImageVector] or custom vector drawable without editing UI code.
 */
object AppIcons {

    object Common {
        val add: ImageVector = Icons.Rounded.Add
        val remove: ImageVector = Icons.Rounded.Remove
        val close: ImageVector = Icons.Rounded.Close
        val check: ImageVector = Icons.Rounded.Check
        val checkCircle: ImageVector = Icons.Rounded.CheckCircle
        val uncheckedCircle: ImageVector = Icons.Rounded.RadioButtonUnchecked
        val back: ImageVector = Icons.AutoMirrored.Rounded.ArrowBack
        val backspace: ImageVector = Icons.AutoMirrored.Rounded.Backspace
        val dropdownArrow: ImageVector = Icons.Rounded.ArrowDropDown
        val arrowDown: ImageVector = Icons.Rounded.KeyboardArrowDown
        val more: ImageVector = Icons.Rounded.MoreHoriz
        val editOutlined: ImageVector = Icons.Outlined.Edit
        val delete: ImageVector = Icons.Rounded.Delete
        val deleteOutlined: ImageVector = Icons.Outlined.Delete
        val reset: ImageVector = Icons.Rounded.RestartAlt
        val restore: ImageVector = Icons.Rounded.Restore
        val refresh: ImageVector = Icons.Rounded.Refresh
        val sync: ImageVector = Icons.Rounded.Sync
        val lock: ImageVector = Icons.Rounded.Lock
        val visible: ImageVector = Icons.Rounded.Visibility
        val hidden: ImageVector = Icons.Rounded.VisibilityOff
        val error: ImageVector = Icons.Rounded.ErrorOutline
        val link: ImageVector = Icons.Rounded.Link
        val linkOff: ImageVector = Icons.Rounded.LinkOff
        val openInNew: ImageVector = Icons.AutoMirrored.Rounded.OpenInNew
        val share: ImageVector = Icons.Rounded.Share
        val tune: ImageVector = Icons.Rounded.Tune
    }

    object Home {
        val home: ImageVector = Icons.Rounded.Home
        val settings: ImageVector = Icons.Rounded.Settings
        val folderOpen: ImageVector = Icons.Rounded.FolderOpen
        val gridView: ImageVector = Icons.Rounded.GridView
        val slideshow: ImageVector = Icons.Rounded.Slideshow
    }

    object Editor {
        val play: ImageVector = Icons.Rounded.PlayArrow
        val playOutlined: ImageVector = Icons.Outlined.PlayArrow
        val pause: ImageVector = Icons.Rounded.Pause
        val replay10: ImageVector = Icons.Rounded.Replay10
        val forward10: ImageVector = Icons.Rounded.Forward10
        val undo: ImageVector = Icons.AutoMirrored.Rounded.Undo
        val redo: ImageVector = Icons.AutoMirrored.Rounded.Redo
        val layers: ImageVector = Icons.Rounded.Layers
        val aspectRatio: ImageVector = Icons.Rounded.AspectRatio
        val smartphone: ImageVector = Icons.Rounded.Smartphone
        val moveResize: ImageVector = Icons.Rounded.OpenWith
    }

    object Media {
        val image: ImageVector = Icons.Rounded.Image
        val imageOutlined: ImageVector = Icons.Outlined.Image
        val photoLibrary: ImageVector = Icons.Rounded.PhotoLibrary
        val video: ImageVector = Icons.Rounded.Videocam
        val videoFile: ImageVector = Icons.Rounded.VideoFile
        val audioFile: ImageVector = Icons.Rounded.AudioFile
        val musicNote: ImageVector = Icons.Rounded.MusicNote
        val upload: ImageVector = Icons.Rounded.Upload
    }

    object Text {
        val bold: ImageVector = Icons.Rounded.FormatBold
        val italic: ImageVector = Icons.Rounded.FormatItalic
        val underline: ImageVector = Icons.Rounded.FormatUnderlined
        val alignLeft: ImageVector = Icons.AutoMirrored.Rounded.FormatAlignLeft
        val alignCenter: ImageVector = Icons.Rounded.FormatAlignCenter
        val alignRight: ImageVector = Icons.AutoMirrored.Rounded.FormatAlignRight
    }

    object DrawingAndMask {
        val brush: ImageVector = Icons.Rounded.Brush
        val ruler: ImageVector = Icons.Rounded.Straighten
        val autoFixOn: ImageVector = Icons.Rounded.AutoFixHigh
        val autoFixOff: ImageVector = Icons.Rounded.AutoFixOff
        val fillColor: ImageVector = Icons.Rounded.FormatColorFill
        val eyedropper: ImageVector = Icons.Rounded.Colorize
    }

    object EffectsAndDepth {
        val sparkle: ImageVector = Icons.Rounded.AutoAwesome
        val flare: ImageVector = Icons.Rounded.Flare
        val vignette: ImageVector = Icons.Rounded.Vignette
        val invertColors: ImageVector = Icons.Rounded.InvertColors
    }

    object AudioAndSpeed {
        val volumeOn: ImageVector = Icons.AutoMirrored.Rounded.VolumeUp
        val volumeOnStatic: ImageVector = Icons.AutoMirrored.Rounded.VolumeUp
        val volumeOff: ImageVector = Icons.AutoMirrored.Rounded.VolumeOff
        val equalizer: ImageVector = Icons.Rounded.GraphicEq
        val speed: ImageVector = Icons.Rounded.Speed
    }

    object Caption {
        val closedCaption: ImageVector = Icons.Rounded.ClosedCaption
        val download: ImageVector = Icons.Rounded.Download
        val copy: ImageVector = Icons.Rounded.ContentCopy
        val save: ImageVector = Icons.Rounded.Save
        val verified: ImageVector = Icons.Rounded.VerifiedUser
        val modelChip: ImageVector = Icons.Rounded.Memory
    }

    object Remover {
        val cutout: ImageVector = Icons.Rounded.AutoFixHigh
        val importZip: ImageVector = Icons.Rounded.FolderOpen
        val savePng: ImageVector = Icons.Rounded.Save
        val savedCheck: ImageVector = Icons.Rounded.CheckCircle
        val photo: ImageVector = Icons.Rounded.PhotoLibrary
        val video: ImageVector = Icons.Rounded.Videocam
        val notice: ImageVector = Icons.Rounded.VerifiedUser
    }

    object Eraser {
        val brush: ImageVector = Icons.Rounded.Brush
        val clear: ImageVector = Icons.Rounded.AutoFixOff
        val undo: ImageVector = Icons.AutoMirrored.Rounded.Undo
        val photo: ImageVector = Icons.Rounded.PhotoLibrary
        val importModel: ImageVector = Icons.Rounded.FolderOpen
        val save: ImageVector = Icons.Rounded.Save
        val savedCheck: ImageVector = Icons.Rounded.CheckCircle
        val useAgain: ImageVector = Icons.Rounded.Refresh
    }

    object AudioTool {
        val tab: ImageVector = Icons.Rounded.GraphicEq
        val video: ImageVector = Icons.Rounded.Videocam
        val music: ImageVector = Icons.Rounded.MusicNote
        val importModel: ImageVector = Icons.Rounded.FolderOpen
        val separation: ImageVector = Icons.Rounded.Layers
        val noiseRemove: ImageVector = Icons.Rounded.AutoFixHigh
        val enhanceSpeech: ImageVector = Icons.Rounded.AutoAwesome
        val export: ImageVector = Icons.Rounded.Save
        val exportedCheck: ImageVector = Icons.Rounded.CheckCircle
        val audioFile: ImageVector = Icons.Rounded.AudioFile
    }

    object Upscale {
        val tab: ImageVector = Icons.Rounded.AutoAwesome
        val photo: ImageVector = Icons.Rounded.PhotoLibrary
        val importModel: ImageVector = Icons.Rounded.FolderOpen
        val start: ImageVector = Icons.Rounded.AutoAwesome
        val save: ImageVector = Icons.Rounded.Save
        val savedCheck: ImageVector = Icons.Rounded.CheckCircle
    }

    object Tts {
        val tab: ImageVector = Icons.Rounded.RecordVoiceOver
        val voice: ImageVector = Icons.Rounded.RecordVoiceOver
        val stop: ImageVector = Icons.Rounded.Stop
        val importModel: ImageVector = Icons.Rounded.FolderOpen
        val saveMp3: ImageVector = Icons.Rounded.Save
        val savedCheck: ImageVector = Icons.Rounded.CheckCircle
        val modelChip: ImageVector = Icons.Rounded.Memory
    }
}
