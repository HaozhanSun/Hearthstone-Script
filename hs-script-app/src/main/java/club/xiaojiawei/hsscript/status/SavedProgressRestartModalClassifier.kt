package club.xiaojiawei.hsscript.status

import java.util.Locale

/** Exact OCR contract for Hearthstone's saved-progress / restart-client modal. */
internal object SavedProgressRestartModalClassifier {
    fun matches(ocrText: String, centeredModalVisible: Boolean): Boolean {
        if (!centeredModalVisible) return false
        val text = normalize(ocrText)

        val savedProgress = text.contains("进度") &&
            (text.contains("已保存") || text.contains("已保生"))
        val restartInstruction = text.contains("重新启动") || text.contains("重新局动") ||
            text.contains("重新啟動")
        val continueInstruction = text.contains("继续游戏") || text.contains("继续游允") ||
            text.contains("繼續遊戲")
        // OCR often cannot read the decorative confirm button at this scale.
        // The distinctive full instruction plus centered-modal visual is the
        // recognition authority; confirm ROI remains diagnostic only.
        val titleConsistent = !text.contains("断开") && !text.contains("斷開") ||
            text.contains("连接") || text.contains("連接")
        return savedProgress && restartInstruction && continueInstruction && titleConsistent
    }

    private fun normalize(value: String): String = value.lowercase(Locale.ROOT)
        .replace(Regex("[\\s\\p{Punct}，。、“”‘’：:！!？?！]"), "")
}
