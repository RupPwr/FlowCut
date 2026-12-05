package com.flowcut.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Standard Sticker & Keyboard Emoji categories matching Gboard's full category layout.
 */
enum class StickerCategory(val label: String, val iconGlyph: String) {
    CUSTOM("Custom", "⭐"),
    RECENT("Recent", "🕒"),
    SMILEYS("Smileys", "😀"),
    PEOPLE("People", "👋"),
    NATURE("Nature", "🐶"),
    FOOD("Food", "🍕"),
    TRAVEL("Travel", "✈️"),
    ACTIVITY("Activity", "🎉"),
    OBJECTS("Objects", "💡"),
    SYMBOLS("Symbols", "❤️"),
    FLAGS("Flags", "🏁")
}

/**
 * Represents a user-selected sticker ready to be applied to the video timeline.
 */
sealed interface SelectedSticker {
    data class Emoji(val glyph: String) : SelectedSticker
    data class ImageFile(val path: String) : SelectedSticker
}

/**
 * Comprehensive Gboard-grade standard Unicode keyboard emoji & sticker catalog
 * organized across all 9 standard keyboard categories (1,350+ unique native color emojis).
 * Rendered natively by Android's system color emoji font (zero custom placeholders).
 */
object StandardEmojiCatalog {

    val SMILEYS: List<String> = listOf(
        // Smiling & Affectionate
        "😀", "😃", "😄", "😁", "😆", "😅", "🤣", "😂",
        "🙂", "🙃", "🫠", "😉", "😊", "😇", "🥰", "😍",
        "🤩", "😘", "😗", "☺️", "😚", "😙", "🥲", "😋",
        "😛", "😜", "🤪", "😝", "🤑", "🤗", "🤭", "🫢",
        "🫣", "🤫", "🤔", "🫡", "🤐", "🤨", "😐", "😑",
        "😶", "🫥", "😶‍🌫️", "😏", "😒", "🙄", "😬", "😮‍💨",
        "🤥", "🫨", "😌", "😔", "😪", "🤤", "😴", "😷",
        "🤒", "🤕", "🤢", "🤮", "🤧", "🥵", "🥶", "🥴",
        "😵", "😵‍💫", "🤯", "🤠", "🥳", "🥸", "😎", "🤓",
        "🧐", "😕", "🫤", "😟", "🙁", "☹️", "😮", "😯",
        "😲", "😳", "🥺", "🥹", "😦", "😧", "😨", "😰",
        "😥", "😢", "😭", "😱", "😖", "😣", "😞", "😓",
        "😩", "😫", "🥱", "😤", "😡", "😠", "🤬", "😈",
        "👿", "💀", "☠️", "💩", "🤡", "👹", "👺", "👻",
        "👽", "👾", "🤖",
        // Cat & Monkey Faces
        "😺", "😸", "😹", "😻", "😼", "😽", "🙀", "😿",
        "😾", "🙈", "🙉", "🙊",
        // Expressive Hearts & Emotion Accents
        "💋", "💌", "💘", "💝", "💖", "💗", "💓", "💞",
        "💕", "💟", "❣️", "💔", "❤️‍🔥", "❤️‍🩹", "❤️", "🩷",
        "🧡", "💛", "💚", "💙", "🩵", "💜", "🤎", "🖤",
        "🩶", "🤍", "💯", "💢", "💥", "💫", "💦", "💨",
        "🕳️", "💬", "👁️‍🗨️", "🗨️", "🗯️", "💭", "💤"
    ).distinct()

    val PEOPLE: List<String> = listOf(
        // Hand Gestures & Palms
        "👋", "🤚", "🖐️", "✋", "🖖", "🫱", "🫲", "🫳",
        "🫴", "🫷", "🫸", "👌", "🤌", "🤏", "✌️", "🤞",
        "🫰", "🤟", "🤘", "🤙", "👈", "👉", "👆", "🖕",
        "👇", "☝️", "🫵", "👍", "👎", "✊", "👊", "🤛",
        "🤜", "👏", "🙌", "🫶", "👐", "🤲", "🤝", "🙏",
        "✍️", "💅", "🤳", "💪", "🦾", "🦿", "🦵", "🦶",
        // Body Parts
        "👂", "🦻", "👃", "🧠", "🫀", "🫁", "🦷", "🦴",
        "👀", "👁️", "👅", "👄", "🫦",
        // People & Ages
        "👶", "🧒", "👦", "👧", "🧑", "👱", "👨", "🧔",
        "👩", "🧓", "👴", "👵",
        // Expressive Poses & Gestures
        "🙍", "🙎", "🙅", "🙆", "💁", "🙋", "🧏", "🙇",
        "🤦", "🤷", "👮", "🕵️", "💂", "🥷", "👷", "🫅",
        "🤴", "👸", "👳", "👲", "🧕", "🤵", "👰", "🤰",
        "🤱", "👼", "🎅", "🤶", "🦸", "🦹", "🧙", "🧚",
        "🧛", "🧜", "🧝", "🧞", "🧟", "🧌",
        // Professions & Roles
        "👨‍⚕️", "👩‍⚕️", "👨‍🎓", "👩‍🎓", "👨‍🏫", "👩‍🏫", "👨‍⚖️", "👩‍⚖️",
        "👨‍🌾", "👩‍🌾", "👨‍🍳", "👩‍🍳", "👨‍🔧", "👩‍🔧", "👨‍🏭", "👩‍🏭",
        "👨‍💼", "👩‍💼", "👨‍🔬", "👩‍🔬", "👨‍💻", "👩‍💻", "👨‍🎤", "👩‍🎤",
        "👨‍🎨", "👩‍🎨", "👨‍✈️", "👩‍✈️", "👨‍🚀", "👩‍🚀", "👨‍🚒", "👩‍🚒",
        // Activities, Dancing & Lifestyle
        "💆", "💇", "🚶", "🧍", "🧎", "🏃", "💃", "🕺",
        "🕴️", "👯", "🧖", "🧗", "🤺", "🏇", "⛷️", "🏂",
        "🏌️", "🏄", "🚣", "🏊", "⛹️", "🏋️", "🚴", "🚵",
        "🤸", "🤼", "🤽", "🤾", "🤹", "🧘", "🛀", "🛌",
        // People Together, Couples & Families
        "🧑‍🤝‍🧑", "👭", "👫", "👬", "💏", "💑", "👨‍👩‍👦", "👨‍👩‍👧",
        "👨‍👩‍👧‍👦", "🗣️", "👤", "👥", "🫂", "👣"
    ).distinct()

    val NATURE: List<String> = listOf(
        // Mammals & Pets
        "🐵", "🐒", "🦍", "🦧", "🐶", "🐕", "🦮", "🐩",
        "🐺", "🦊", "🦝", "🐱", "🐈", "🐈‍⬛", "🦁", "🐯",
        "🐅", "🐆", "🐴", "🫎", "🫏", "🐎", "🦄", "🦓",
        "🦌", "🦬", "🐮", "🐂", "🐃", "🐄", "🐷", "🐖",
        "🐗", "🐽", "🐏", "🐑", "🐐", "🐪", "🐫", "🦙",
        "🦒", "🐘", "🦣", "🦏", "🦛", "🐭", "🐁", "🐀",
        "🐹", "🐰", "🐇", "🐿️", "🦫", "🦔", "🦇", "🐻",
        "🐻‍❄️", "🐨", "🐼", "🦥", "🦦", "🦨", "🦘", "🦡",
        "🐾",
        // Birds
        "🦃", "🐔", "🐓", "🐣", "🐤", "🐥", "🐦", "🐧",
        "🕊️", "🦅", "🦆", "🦢", "🦉", "🦤", "🪶", "🦩",
        "🦚", "🦜", "🪽", "🐦‍⬛", "🪿",
        // Reptiles, Amphibians & Marine Life
        "🐸", "🐊", "🐢", "🦎", "🐍", "🐲", "🐉", "🦕",
        "🦖", "🐳", "🐋", "🐬", "🦭", "🐟", "🐠", "🐡",
        "🦈", "🐙", "🐚", "🪸", "🪼", "🦀", "🦞", "🦐",
        "🦑", "🦪",
        // Insects & Bugs
        "🐌", "🦋", "🐛", "🐜", "🐝", "🪲", "🐞", "🦗",
        "🪳", "🕷️", "🕸️", "🦂", "🦟", "🪰", "🪱", "🦠",
        // Flowers, Plants & Trees
        "💐", "🌸", "💮", "🪷", "🏵️", "🌹", "🥀", "🌺",
        "🌻", "🌼", "🌷", "🪻", "🌱", "🪴", "🌲", "🌳",
        "🌴", "🌵", "🌾", "🌿", "☘️", "🍀", "🍁", "🍂",
        "🍃", "🪹", "🪺", "🍄"
    ).distinct()

    val FOOD: List<String> = listOf(
        // Fruits
        "🍇", "🍈", "🍉", "🍊", "🍋", "🍌", "🍍", "🥭",
        "🍎", "🍏", "🍐", "🍑", "🍒", "🍓", "🫐", "🥝",
        "🍅", "🫒", "🥥",
        // Vegetables
        "🥑", "🍆", "🥔", "🥕", "🌽", "🌶️", "🫑", "🥒",
        "🥬", "🥦", "🧄", "🧅", "🥜", "🫘", "🌰", "🫚",
        "🫛",
        // Bakery, Fast Food & Prepared Dishes
        "🍞", "🥐", "🥖", "🫓", "🥨", "🥯", "🥞", "🧇",
        "🧀", "🍖", "🍗", "🥩", "🥓", "🍔", "🍟", "🍕",
        "🌭", "🥪", "🌮", "🌯", "🫔", "🥙", "🧆", "🥚",
        "🍳", "🥘", "🍲", "🫕", "🥣", "🥗", "🍿", "🧈",
        "🧂", "🥫",
        // Asian & World Dishes
        "🍱", "🍘", "🍙", "🍚", "🍛", "🍜", "🍝", "🍠",
        "🍢", "🍣", "🍤", "🍥", "🥮", "🍡", "🥟", "🥠",
        "🥡",
        // Sweets & Desserts
        "🍦", "🍧", "🍨", "🍩", "🍪", "🎂", "🍰", "🧁",
        "🥧", "🍫", "🍬", "🍭", "🍮", "🍯",
        // Beverages
        "🍼", "🥛", "☕", "🫖", "🍵", "🍶", "🍾", "🍷",
        "🍸", "🍹", "🍺", "🍻", "🥂", "🥃", "🫗", "🥤",
        "🧋", "🧃", "🧉", "🧊",
        // Tableware
        "🥢", "🍽️", "🍴", "🥄", "🔪", "🫙", "🏺"
    ).distinct()

    val TRAVEL: List<String> = listOf(
        // Maps, Landscapes & Nature Places
        "🌍", "🌎", "🌏", "🌐", "🗺️", "🗾", "🧭", "🏔️",
        "⛰️", "🌋", "🗻", "🏕️", "🏖️", "🏜️", "🏝️", "🏞️",
        // Buildings & Landmarks
        "🏟️", "🏛️", "🏗️", "🧱", "🪨", "🪵", "🛖", "🏘️",
        "🏚️", "🏠", "🏡", "🏢", "🏣", "🏤", "🏥", "🏦",
        "🏨", "🏩", "🏪", "🏫", "🏬", "🏭", "🏯", "🏰",
        "💒", "🗼", "🗽", "⛪", "🕌", "🛕", "🕍", "⛩️",
        "🕋", "⛲", "⛺",
        // Scenes & Attractions
        "🌁", "🌃", "🏙️", "🌄", "🌅", "🌆", "🌇", "🌉",
        "♨️", "🎠", "🛝", "🎡", "🎢", "💈", "🎪",
        // Ground Transport
        "🚂", "🚃", "🚄", "🚅", "🚆", "🚇", "🚈", "🚉",
        "🚊", "🚝", "🚞", "🚋", "🚌", "🚍", "🚎", "🚐",
        "🚑", "🚒", "🚓", "🚔", "🚕", "🚖", "🚗", "🚘",
        "🚙", "🛻", "🚚", "🚛", "🚜", "🏎️", "🏍️", "🛵",
        "🦽", "🦼", "🛺", "🚲", "🛴", "🛹", "🛼", "🚏",
        "🛣️", "🛤️", "🛢️", "⛽", "🛞", "🚨", "🚥", "🚦",
        "🛑", "🚧",
        // Water & Air Transport
        "⚓", "🛟", "⛵", "🛶", "🚤", "🛳️", "⛴️", "🛥️",
        "🚢", "✈️", "🛩️", "🛫", "🛬", "🪂", "💺", "🚁",
        "🚟", "🚠", "🚡", "🛰️", "🚀", "🛸", "🛎️", "🧳",
        // Time, Space & Weather
        "⌛", "⏳", "⌚", "⏰", "⏱️", "⏲️", "🕰️", "🕛",
        "🌑", "🌒", "🌓", "🌔", "🌕", "🌖", "🌗", "🌘",
        "🌙", "🌚", "🌛", "🌜", "🌡️", "☀️", "🌝", "🌞",
        "🪐", "⭐", "🌟", "🌠", "🌌", "☁️", "⛅", "⛈️",
        "🌤️", "🌥️", "🌦️", "🌧️", "🌨️", "🌩️", "🌪️", "🌫️",
        "🌬️", "🌀", "🌈", "🌂", "☂️", "☔", "⛱️", "⚡",
        "❄️", "☃️", "⛄", "☄️", "🔥", "💧", "🌊"
    ).distinct()

    val ACTIVITY: List<String> = listOf(
        // Celebrations & Events
        "🎃", "🎄", "🎆", "🎇", "🧨", "✨", "🎈", "🎉",
        "🎊", "🎋", "🎍", "🎎", "🎏", "🎐", "🎑", "🧧",
        "🎀", "🎁", "🎗️", "🎟️", "🎫",
        // Awards & Medals
        "🎖️", "🏆", "🏅", "🥇", "🥈", "🥉",
        // Sports
        "⚽", "⚾", "🥎", "🏀", "🏐", "🏈", "🏉", "🎾",
        "🥏", "🎳", "🏏", "🏑", "🏒", "🥍", "🏓", "🏸",
        "🥊", "🥋", "🥅", "⛳", "⛸️", "🎣", "🤿", "🎽",
        "🎿", "🛷", "🥌",
        // Games & Recreation
        "🎯", "🪀", "🪁", "🔫", "🎱", "🔮", "🪄", "🎮",
        "🕹️", "🎰", "🎲", "🧩", "🧸", "🪅", "🪩", "🪆",
        "♠️", "♥️", "♦️", "♣️", "♟️", "🃏", "🀄", "🎴",
        // Arts, Crafts & Performance
        "🎭", "🖼️", "🎨", "🧵", "🪡", "🧶", "🪢", "🎬",
        // Music & Instruments
        "🎼", "🎵", "🎶", "🎙️", "🎚️", "🎛️", "🎤", "🎧",
        "📻", "🎷", "🪗", "🎸", "🎹", "🎺", "🎻", "🪕",
        "🥁", "🪘", "🪇", "🪈"
    ).distinct()

    val OBJECTS: List<String> = listOf(
        // Clothing & Accessories
        "👓", "🕶️", "🥽", "🥼", "🦺", "👔", "👕", "👖",
        "🧣", "🧤", "🧥", "🧦", "👗", "👘", "🥻", "🩱",
        "🩲", "🩳", "👙", "👚", "🪭", "👛", "👜", "👝",
        "🛍️", "🎒", "🩴", "👞", "👟", "🥾", "🥿", "👠",
        "👡", "🩰", "👢", "🪮", "👑", "👒", "🎩", "🎓",
        "🧢", "🪖", "⛑️", "📿", "💄", "💍", "💎",
        // Sound, Phone & Tech
        "🔇", "🔈", "🔉", "🔊", "📢", "📣", "📯", "🔔",
        "🔕", "📱", "📲", "☎️", "📞", "📟", "📠", "🔋",
        "🪫", "🔌", "💻", "🖥️", "🖨️", "⌨️", "🖱️", "🖲️",
        "💽", "💾", "💿", "📀", "🧮", "🎥", "🎞️", "📽️",
        "📺", "📷", "📸", "📹", "📼", "🔍", "🔎", "🕯️",
        "💡", "🔦", "🏮", "🪔",
        // Books, Money & Office
        "📔", "📕", "📖", "📗", "📘", "📙", "📚", "📓",
        "📒", "📃", "📜", "📄", "📰", "🗞️", "📑", "🔖",
        "🏷️", "💰", "🪙", "💴", "💵", "💶", "💷", "💸",
        "💳", "🧾", "💹", "✉️", "📧", "📨", "📩", "📤",
        "📥", "📦", "📫", "📪", "📬", "📭", "📮", "🗳️",
        "✏️", "✒️", "🖋️", "🖊️", "🖌️", "🖍️", "📝", "💼",
        "📁", "📂", "🗂️", "📅", "📆", "🗒️", "🗓️", "📇",
        "📈", "📉", "📊", "📋", "📌", "📍", "📎", "🖇️",
        "📏", "📐", "✂️", "🗃️", "🗄️", "🗑️",
        // Security, Tools & Science
        "🔒", "🔓", "🔏", "🔐", "🔑", "🗝️", "🔨", "🪓",
        "⛏️", "⚒️", "🛠️", "🗡️", "⚔️", "💣", "🪃", "🏹",
        "🛡️", "🪚", "🔧", "🪛", "🔩", "⚙️", "🗜️", "⚖️",
        "🦯", "🔗", "⛓️", "🪝", "🧰", "🧲", "🪜", "⚗️",
        "🧪", "🧫", "🧬", "🔬", "🔭", "📡",
        // Medical & Household
        "💉", "🩸", "💊", "🩹", "🩼", "🩺", "🩻", "🚪",
        "🛗", "🪞", "🪟", "🛏️", "🛋️", "🪑", "🚽", "🪠",
        "🚿", "🛁", "🪤", "🪒", "🧴", "🧷", "🧹", "🧺",
        "🧻", "🪣", "🧼", "🫧", "🪥", "🧽", "🧯", "🛒",
        "🚬", "⚰️", "🪦", "⚱️", "🧿", "🪬", "🗿", "🪧",
        "🪪"
    ).distinct()

    val SYMBOLS: List<String> = listOf(
        // Transport & Warning Signs
        "🏧", "🚮", "🚰", "♿", "🚹", "🚺", "🚻", "🚼",
        "🚾", "🛂", "🛃", "🛄", "🛅", "⚠️", "🚸", "⛔",
        "🚫", "🚳", "🚭", "🚯", "🚱", "🚷", "📵", "🔞",
        "☢️", "☣️",
        // Arrows
        "⬆️", "↗️", "➡️", "↘️", "⬇️", "↙️", "⬅️", "↖️",
        "↕️", "↔️", "↩️", "↪️", "⤴️", "⤵️", "🔃", "🔄",
        "🔙", "🔚", "🔛", "🔜", "🔝",
        // Religion, Peace & Zodiac
        "🛐", "⚛️", "🕉️", "✡️", "☸️", "☯️", "✝️", "☦️",
        "☪️", "☮️", "🕎", "🔯", "🪯", "♈", "♉", "♊",
        "♋", "♌", "♍", "♎", "♏", "♐", "♑", "♒",
        "♓", "⛎",
        // Media & Controls
        "🔀", "🔁", "🔂", "▶️", "⏩", "⏭️", "⏯️", "◀️",
        "⏪", "⏮️", "🔼", "⏫", "🔽", "⏬", "⏸️", "⏹️",
        "⏺️", "⏏️", "🎦", "🔅", "🔆", "📶", "🛜", "📳",
        "📴",
        // Math, Checks & Punctuation
        "♾️", "♻️", "⚜️", "🔱", "📛", "🔰", "⭕", "✅",
        "☑️", "✔️", "❌", "❎", "➕", "➖", "➗", "✖️",
        "🟰", "➰", "➿", "〽️", "✳️", "✴️", "❇️", "‼️",
        "⁉️", "❓", "❔", "❕", "❗", "〰️", "©️", "®️",
        "™️",
        // Keycaps & Badges
        "#️⃣", "*️⃣", "0️⃣", "1️⃣", "2️⃣", "3️⃣", "4️⃣", "5️⃣",
        "6️⃣", "7️⃣", "8️⃣", "9️⃣", "🔟", "🔠", "🔡", "🔢",
        "🔣", "🔤", "🅰️", "🆎", "🅱️", "🆑", "🆒", "🆓",
        "ℹ️", "🆔", "Ⓜ️", "🆕", "🆖", "🅾️", "🆗", "🅿️",
        "🆘", "🆙", "🆚", "🈁", "🉐", "🈹", "🈯", "🈺",
        "㊗️", "㊙️",
        // Geometric Shapes & Colors
        "🔴", "🟠", "🟡", "🟢", "🔵", "🟣", "🟤", "⚫",
        "⚪", "🟥", "🟧", "🟨", "🟩", "🟦", "🟪", "🟫",
        "⬛", "⬜", "◼️", "◻️", "◾", "◽", "▪️", "▫️",
        "🔶", "🔷", "🔸", "🔹", "🔺", "🔻", "💠", "🔘",
        "🔳", "🔲"
    ).distinct()

    val FLAGS: List<String> = listOf(
        // Special & Popular Flags
        "🏁", "🚩", "🎌", "🏴", "🏳️", "🏳️‍🌈", "🏴‍☠️",
        "🇮🇳", "🇺🇸", "🇬🇧", "🇨🇦", "🇦🇺", "🇩🇪", "🇫🇷", "🇮🇹",
        "🇪🇸", "🇵🇹", "🇳🇱", "🇧🇪", "🇨🇭", "🇦🇹", "🇸🇪", "🇳🇴",
        "🇩🇰", "🇫🇮", "🇮🇸", "🇮🇪", "🇵🇱", "🇨🇿", "🇭🇺", "🇬🇷",
        "🇹🇷", "🇷🇺", "🇺🇦", "🇷🇴", "🇧🇬", "🇭🇷", "🇷🇸", "🇸🇰",
        "🇸🇮", "🇱🇹", "🇱🇻", "🇪🇪",
        // Asia & Middle East
        "🇯🇵", "🇰🇷", "🇨🇳", "🇭🇰", "🇹🇼", "🇸🇬", "🇲🇾", "🇮🇩",
        "🇹🇭", "🇻🇳", "🇵🇭", "🇵🇰", "🇧🇩", "🇱🇰", "🇳🇵", "🇧🇹",
        "🇲🇻", "🇲🇲", "🇰🇭", "🇱🇦", "🇲🇳", "🇰🇿", "🇺🇿", "🇦🇫",
        "🇦🇪", "🇸🇦", "🇶🇦", "🇰🇼", "🇴🇲", "🇧🇭", "🇯🇴", "🇱🇧",
        "🇮🇶", "🇮🇷", "🇮🇱", "🇵🇸", "🇪🇬",
        // Americas
        "🇲🇽", "🇧🇷", "🇦🇷", "🇨🇴", "🇨🇱", "🇵🇪", "🇻🇪", "🇪🇨",
        "🇺🇾", "🇵🇾", "🇧🇴", "🇨🇷", "🇵🇦", "🇨🇺", "🇯🇲", "🇩🇴",
        "🇵🇷", "🇬🇹", "🇭🇳", "🇸🇻", "🇳🇮", "🇹🇹", "🇧🇸",
        // Africa
        "🇿🇦", "🇳🇬", "🇰🇪", "🇬🇭", "🇪🇹", "🇲🇦", "🇩🇿", "🇹🇳",
        "🇹🇿", "🇺🇬", "🇿🇼", "🇸🇳", "🇨🇲", "🇨🇮", "🇲🇺", "🇷🇼",
        // Oceania & Sub-regions
        "🇳🇿", "🇫🇯", "🇵🇬", "🇼🇸", "🇹🇴",
        "🏴󠁧󠁢󠁥󠁮󠁧󠁿", "🏴󠁧󠁢󠁳󠁣󠁴󠁿", "🏴󠁧󠁢󠁷󠁬󠁳󠁿", "🇪🇺", "🇺🇳"
    ).distinct()

    val byCategory: Map<StickerCategory, List<String>> = mapOf(
        StickerCategory.SMILEYS to SMILEYS,
        StickerCategory.PEOPLE to PEOPLE,
        StickerCategory.NATURE to NATURE,
        StickerCategory.FOOD to FOOD,
        StickerCategory.TRAVEL to TRAVEL,
        StickerCategory.ACTIVITY to ACTIVITY,
        StickerCategory.OBJECTS to OBJECTS,
        StickerCategory.SYMBOLS to SYMBOLS,
        StickerCategory.FLAGS to FLAGS
    )
}

/**
 * Pure, deterministic sticker catalog & history operations (fully JVM unit-testable).
 */
object StickerCatalogLogic {
    const val DEFAULT_MAX_RECENTS = 42
    const val DEFAULT_MAX_CUSTOM_EMOJIS = 48
    const val MAX_CUSTOM_EMOJI_CHARS = 16

    fun resolveEmojisForCategory(
        category: StickerCategory,
        recentEmojis: List<String>
    ): List<String> {
        return when (category) {
            StickerCategory.CUSTOM -> emptyList()
            StickerCategory.RECENT -> recentEmojis
            else -> StandardEmojiCatalog.byCategory[category].orEmpty()
        }
    }

    fun addRecentEmoji(
        current: List<String>,
        glyph: String,
        maxSize: Int = DEFAULT_MAX_RECENTS
    ): List<String> {
        val cleaned = glyph.trim()
        if (cleaned.isEmpty()) return current
        val limit = maxSize.coerceAtLeast(1)
        return (listOf(cleaned) + current.filterNot { it == cleaned }).take(limit)
    }

    fun sanitizeKeyboardEmojiInput(rawInput: String): String {
        val trimmed = rawInput.trim().replace("\n", "").replace("\r", "")
        if (trimmed.isEmpty()) return ""
        if (trimmed.length <= MAX_CUSTOM_EMOJI_CHARS) return trimmed
        var cut = MAX_CUSTOM_EMOJI_CHARS
        // Avoid splitting a UTF-16 surrogate pair in half (which produces an invalid orphaned high surrogate)
        if (cut > 0 && Character.isHighSurrogate(trimmed[cut - 1])) {
            cut--
        }
        return trimmed.substring(0, cut)
    }

    fun addCustomEmoji(
        current: List<String>,
        rawInput: String,
        maxSize: Int = DEFAULT_MAX_CUSTOM_EMOJIS
    ): List<String> {
        val cleaned = sanitizeKeyboardEmojiInput(rawInput)
        if (cleaned.isEmpty()) return current
        val limit = maxSize.coerceAtLeast(1)
        return (listOf(cleaned) + current.filterNot { it == cleaned }).take(limit)
    }

    fun removeCustomEmoji(current: List<String>, glyph: String): List<String> {
        return current.filterNot { it == glyph }
    }

    fun detectImageExtension(mimeType: String?, uriPath: String?): String {
        val normalizedMime = mimeType?.lowercase(Locale.US).orEmpty()
        return when {
            normalizedMime.contains("png") -> ".png"
            normalizedMime.contains("webp") -> ".webp"
            normalizedMime.contains("gif") -> ".gif"
            normalizedMime.contains("jpeg") || normalizedMime.contains("jpg") -> ".jpg"
            else -> {
                val ext = uriPath?.substringAfterLast('.', "")?.lowercase(Locale.US).orEmpty()
                when (ext) {
                    "png" -> ".png"
                    "webp" -> ".webp"
                    "gif" -> ".gif"
                    "jpeg", "jpg" -> ".jpg"
                    else -> ".png"
                }
            }
        }
    }
}

/**
 * Persistent storage for user Custom Stickers (imported Gallery images & custom keyboard emojis)
 * and Recent Emojis inside app-private storage so stickers survive cache clears and restarts.
 */
object CustomStickerStorage {
    private const val PREFS_NAME = "flowcut_stickers_prefs"
    private const val KEY_RECENT_EMOJIS = "recent_emojis_v1"
    private const val KEY_CUSTOM_EMOJIS = "custom_emojis_v1"
    private const val DELIMITER = "\u001F"
    private const val CUSTOM_STICKERS_DIR = "custom_stickers"
    private val IMAGE_EXTENSIONS = setOf("png", "webp", "jpg", "jpeg", "gif")

    fun stickersDir(context: Context): File {
        return File(context.filesDir, CUSTOM_STICKERS_DIR).apply { mkdirs() }
    }

    fun loadCustomImageStickers(context: Context): List<String> {
        val dir = File(context.filesDir, CUSTOM_STICKERS_DIR)
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles { file ->
            file.isFile && file.length() > 0L && file.extension.lowercase(Locale.US) in IMAGE_EXTENSIONS
        }?.sortedByDescending { it.lastModified() }
            ?.map { it.absolutePath }
            .orEmpty()
    }

    fun importImageSticker(context: Context, uri: Uri): String? {
        var outFile: File? = null
        return try {
            val mime = context.contentResolver.getType(uri)
            val ext = StickerCatalogLogic.detectImageExtension(mime, uri.path)
            val dir = stickersDir(context)
            val unique = UUID.randomUUID().toString().substring(0, 8)
            val target = File(dir, "sticker_${System.currentTimeMillis()}_$unique$ext")
            outFile = target
            val copied = context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output)
                }
                true
            } ?: false
            if (copied && target.exists() && target.length() > 0L) {
                target.absolutePath
            } else {
                runCatching { target.delete() }
                null
            }
        } catch (_: Throwable) {
            runCatching { outFile?.delete() }
            null
        }
    }

    fun deleteCustomImageSticker(context: Context, filePath: String): Boolean {
        return try {
            val dirCanonical = stickersDir(context).canonicalPath
            val target = File(filePath)
            val targetCanonical = target.canonicalPath
            if (targetCanonical.startsWith(dirCanonical + File.separator) && target.exists()) {
                target.delete()
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun loadRecentEmojis(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_RECENT_EMOJIS, null)
            .orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.split(DELIMITER).filter { it.isNotBlank() }
    }

    fun saveRecentEmojis(context: Context, emojis: List<String>) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECENT_EMOJIS, emojis.joinToString(DELIMITER))
            .apply()
    }

    fun loadCustomEmojis(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CUSTOM_EMOJIS, null)
            .orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.split(DELIMITER).filter { it.isNotBlank() }
    }

    fun saveCustomEmojis(context: Context, emojis: List<String>) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM_EMOJIS, emojis.joinToString(DELIMITER))
            .apply()
    }

    /**
     * Decodes a lightweight, EXIF-oriented thumbnail bitmap for custom image sticker grid tiles.
     * Safe to run on Dispatchers.IO without blocking the UI thread.
     */
    fun decodeStickerThumbnailBitmap(filePath: String, maxDimPx: Int = 192): Bitmap? {
        val file = File(filePath)
        if (!file.exists() || !file.canRead()) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(filePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            while (maxDim / (sampleSize * 2) >= maxDimPx) {
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = BitmapFactory.decodeFile(filePath, opts) ?: return null

            val orientation = try {
                ExifInterface(filePath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } catch (_: Throwable) {
                ExifInterface.ORIENTATION_NORMAL
            }
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f)
                    matrix.postScale(-1f, 1f)
                }
            }
            if (!matrix.isIdentity) {
                val oriented = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
                if (oriented != raw) raw.recycle()
                oriented
            } else {
                raw
            }
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * Pure, deterministic state logic for temporary Sticker Bottom Sheet previews.
 * Ensures single-click stickers render immediately in Preview without mutating committed
 * Timeline/Project layer items, Undo history, or AutoSave until the user explicitly taps Done.
 */
object StickerPreviewSessionLogic {

    const val TEMPORARY_PREVIEW_ID: String = "__temp_sticker_preview__"

    /**
     * Builds an ephemeral preview [OverlayItem] guaranteed to be visible at [playheadUs].
     * Reuses a single deterministic ID in add mode so rapid sticker browsing reuses one GPU texture slot.
     */
    fun buildTemporaryPreviewItem(
        stickerGlyph: String = "",
        mediaPath: String = "",
        intrinsicWidth: Int = 0,
        intrinsicHeight: Int = 0,
        playheadUs: Long,
        projectTotalDurationUs: Long,
        topZIndex: Int,
        replaceTarget: OverlayItem? = null
    ): OverlayItem? {
        if (stickerGlyph.isBlank() && mediaPath.isBlank()) return null
        if (replaceTarget != null) {
            return replaceTarget.copy(
                text = stickerGlyph,
                mediaPath = mediaPath,
                intrinsicWidth = if (mediaPath.isNotBlank()) intrinsicWidth else 0,
                intrinsicHeight = if (mediaPath.isNotBlank()) intrinsicHeight else 0
            )
        }
        val previewEndUs = maxOf(projectTotalDurationUs, playheadUs, OverlayItem.MIN_DURATION_US) + 1_000_000L
        return OverlayItem(
            id = TEMPORARY_PREVIEW_ID,
            type = LayerType.STICKER,
            laneIndex = 0,
            zIndex = topZIndex.coerceAtLeast(1),
            startUs = 0L,
            endUs = previewEndUs,
            text = stickerGlyph,
            mediaPath = mediaPath,
            intrinsicWidth = if (mediaPath.isNotBlank()) intrinsicWidth else 0,
            intrinsicHeight = if (mediaPath.isNotBlank()) intrinsicHeight else 0
        )
    }

    /**
     * Merges committed project [committedItems] with active [temporaryItems] for Preview rendering ONLY.
     * Never mutates [committedItems].
     */
    fun mergeForPreview(
        committedItems: List<OverlayItem>,
        temporaryItems: List<OverlayItem>,
        replaceTargetId: String? = null
    ): List<OverlayItem> {
        if (temporaryItems.isEmpty()) return committedItems
        if (replaceTargetId != null) {
            val replacement = temporaryItems.last()
            var replaced = false
            val merged = committedItems.map { item ->
                if (item.id == replaceTargetId) {
                    replaced = true
                    replacement
                } else {
                    item
                }
            }
            return if (replaced) merged else merged + replacement
        }
        return committedItems + temporaryItems
    }
}
