package pl.ekim.fm1_flasher

import com.workeffortwaste.protocol.FlashAppIdentity

fun validateImportedImage(bytes: ByteArray, key: Int) {
    require(bytes.size == FlashLayout.SIZE) { "Select a full 1 MiB FM-1 flash backup." }
    if (Board.ofImage(bytes, key) == Board.SMK37) Board.requireMatch(Board.FM1, Board.SMK37, "flash image")
    val layout = FlashLayout.analyze(bytes, key)
    require(layout.fm1Evidence && layout.layoutValid && layout.appValid) {
        "This file does not contain a valid FM-1 flash image."
    }
}

data class ImportedImage(val bytes: ByteArray, val title: String, val family: String, val product: String) {
    companion object {
        fun inspect(shelf: Shelf, bytes: ByteArray): ImportedImage {
            val key = 0x980F
            validateImportedImage(bytes, key)
            val labels = shelf.PackageLabels()
            val fingerprint = appFingerprint(bytes, key)
            val known = labels.match(fingerprint, key)
            val product = FlashAppIdentity.extract(bytes, Regex("FM-1_[0-9]{1,16}")::matches)
                ?: labels.product(fingerprint, key)
            val label = known?.first ?: product?.let(Catalog(shelf)::titleForProduct) ?: product
            return ImportedImage(bytes, label ?: "unknown firmware", known?.second.orEmpty(), product ?: "unknown firmware")
        }
    }
}
