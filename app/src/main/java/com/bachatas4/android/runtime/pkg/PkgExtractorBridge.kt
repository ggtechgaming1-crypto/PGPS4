package com.bachatas4.android.runtime.pkg

import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.RSAPrivateCrtKeySpec
import javax.crypto.Cipher

enum class PkgStatus {
    OK,
    NEED_PASSCODE,
    CANCELLED,
    ERROR
}

data class PkgExtractResult(
    val status: PkgStatus,
    val outputPath: String?,
    val errorMessage: String?
)

data class PkgProbeResult(
    val titleId: String?,
    val totalBytes: Long,
    val pfsSize: Long,
    val contentId: String?,
    val status: PkgStatus,
    val errorMessage: String?
)

interface PkgProgressListener {
    fun onProgress(doneBytes: Long, totalBytes: Long, currentFile: String?)
}

object PkgRsa {
    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        var i = 0
        while (i < hex.length) {
            out[i / 2] = ((Character.digit(hex[i], 16) shl 4) + Character.digit(hex[i + 1], 16)).toByte()
            i += 2
        }
        return out
    }

    private fun buildKey(
        nHex: String,
        eHex: String,
        dHex: String,
        pHex: String,
        qHex: String,
        dpHex: String,
        dqHex: String,
        qinvHex: String
    ): RSAPrivateCrtKey {
        val spec = RSAPrivateCrtKeySpec(
            BigInteger(1, hexToBytes(nHex)),
            BigInteger(1, hexToBytes(eHex)),
            BigInteger(1, hexToBytes(dHex)),
            BigInteger(1, hexToBytes(pHex)),
            BigInteger(1, hexToBytes(qHex)),
            BigInteger(1, hexToBytes(dpHex)),
            BigInteger(1, hexToBytes(dqHex)),
            BigInteger(1, hexToBytes(qinvHex))
        )
        return KeyFactory.getInstance("RSA").generatePrivate(spec) as RSAPrivateCrtKey
    }

    private val ekpfsKey: RSAPrivateCrtKey by lazy {
        buildKey(
            nHex = "c6cf71e7e59af0d12a2c458bf92a0ec143058bc37117801dcd497dde359d259ba0d7a0f27d6c087eaa5502682b23c644b84418eb56cf16a24803c9e74f87eb3d30c31588bf20e79dff770cde1d241e63a94f8abf5bbe601968333bfced9f474e5ff8eacb3d00bd6701f92c6dc6ac1364e76714f3dc52696ab9832c4230131bb2d8a5020d79ed96b10df8cc0cdf81954f035809570e80692efeff5277ea7528a8fbc9bebf9fbbb7798e1805e180bd50349481d353c269a2d24ccf6cf4572c104a3ffb22fd8b97e2c95ba62bcdd61b6bdb687f4bc2a05034c005e58def2467ff9340cf2d62a2a050b1f13aa83dfd80d1f9b80522afc8354590588ee33a7cbd3e27",
            eHex = "00010001",
            dHex = "7f76cd0ee2d4de051cc6d9a80e8dfa7bca1eaa271a40f8f1228735dddbfdeef8c2bcbd01fb8be23e63b2b1225c56496e11be07440b9a2666d1492c8fd31bcfa4a1b8d1fba49ed2212883098af6a00ba3d60f9b6368ccbc0c4e145b27a4a9f42bb9b87bc0e651ad1d77d46bb9ce20d126667e5e9ea2e96b90f373b8528f4411030c1397393d132258d5438249da6e7ca1c58ca5b009e0ce3ddff49d3c9715e26ac72b3c509323dbba4a226644ac78bb0e1a2743b57167aff4ab48469373d042ab9363e56c9ade5024c0237d99793f2207e0c148561bdf830912b42d456bc9c06885999079961ad7f54d1f3783404aec3937a680927dc580c7d66ffe8a7989c6b1",
            pHex = "fef6bf1d69ab16250847556b86e43588722ab13df8b644cab3ab19d10424280a7455b8154509cc131cf2ba37a903908f0210ff257986cc18509a105f5b4c1c4eb0a7e359b12da0c6b0202c213312b3af723483cd522faf0f205a1bc0e2a376340fd7fcc141c9f979401742213e9dfdc7c150de445ac931896a7805be65b4e82d",
            qHex = "c79e4758007d6282b0d22281d4a8971b790c3ab0d7c930e3c3538e57eff09b9fb39052c6942236aae64a5f721d70e87658c8b291ce9cc3e9097f2e4797cc9039153531de1f0c8c0dc1c292be97bf2f91a18c7d50a8212fd7a29a7eb5a72a9002d9f33dd1ebb8e05a799e7d8dca186dbd9ea180286b2afe51249b6f4d84778023",
            dpHex = "6d48e0544025c84129524227ebd2c7ab6b9c270ab41f944efa421db7bcb9aebc046f758f105f89acab9cd2fae6a4138368d45638fee52b78449c34e65aa0be0570ad15c32d31ac975d88fcc1623de2ed11dbb69efc5a5a03f6cf08d45d90c92ab99bcfc81a65f35be87fcfa5a64c5c2a120f92a5e3f0171e9a974586fddb5425",
            dqHex = "2a51ce02442850e830207c9c55bf6039bcd1f0e768f8085b611fa7bfd0e88bb5b1d5d916ac750c6df2e0b59775d268161f007d8b17e8784841712b18968011db68399cd6e0724286f01b160d3e12943d25a8a9309e545ad6366cd68c20628fa16b1f7c6db2b1c12ead36029c3aca2f09d2459eebf2bc6caa3b3e90bc3867354d",
            qinvHex = "0b671c0d6c57d3e7056594315655fd2808fa058acc5539619763a016273dedc116402a12ea6fd9d85856a8568b0d385e1e803b5f40806f624f28a269f3d3f7fdb2c3524320929d978da01507156ea40d56d3371ac49edf0249b80a8462f5fab93fa40976ccaab99ba64fc16a64ced877ab4bf9a0aedaf167877c985c7eb873f5"
        )
    }

    private val dk3Key: RSAPrivateCrtKey by lazy {
        buildKey(
            nHex = "d212fc335f6ddb831609628b0356273782d477853529392d526b8c4c8cfb06c1845be7d4f7bcd24e6245cd2abbd77776453655273fb3f5f98eda4befaa59aeb39bea5498d206326a58312ae0d44f90b50a7decf43a9c52672d99318e0c43e682fe0746e12e50d41f2d2f7ed908ba06b3bf2e203f4e3ffe44ffaa50435791699449158282e40f4c8d9d2cc95b1d64bf888bd4c594e76547841ee57910fb989347b97d8512a640982cf792bc951932ede890560d65c1aa78c62e54fd5f54a1f67ee5e05f61c120b4b9b4330870e4df8956ed012946775f8cb8a9f51e2eb3b9bfe009b78d28d4a6c3b81e1f07ebb4120b95b88530fddc3913d07cdc8fedf9c9a3c1",
            eHex = "00010001",
            dHex = "32d903908fbdb08f572b285e0b8db3ea5cd17ea890888cdd6a80bbb1dfc1f70daa32f0b77ccb88800e8b64b0be4cd60e9b8c1e2a64e1f35cd77601415e935c94fedd4662c31b5ae2a0bc2debc3980aa7b7856970682b644ab31fcc7ddc7c26f477f65cf2ae5a442dd3ab16620419bafb90ffe23050896ecb56b2ebc09116925e308eaec7945dfd35e120f8ad3ebc08bfc036749fd5bb5208fd0666f37ab304f475295de95faa1030b20f5a1ac12ab3fecb21ad80ec8f20091cdbc55894c29cc6ce82653e5790bca98b06b4f072f677df9864f1ecfe372dbcae8c08811fc3c9891ac742824b2edc8e8d73ceb1cc01d90870873c4408ec498f815ae240ff77fc0d",
            pHex = "f967ad9912310c56a22e161c46b34d5b43be42a2f686968042c3c73fc342f58749339f075d6e2c04fde3e1b2ae0a0cf0c7a61ca16350c8099c5124526c5e5ebd1e2706bbbc9e94e135d46db3cb3c68dd68b3fe6ccb8d8220762363b7e96810014edcba275d01c12d805e2baf826bd884b6105286a7898eae9ae289c6f7d587fb",
            qHex = "d7a10f9a8bf2c91195329a8cf0d94047f568a00dbdc1fc432f65f9c3610f257754add758ac8440608d3ff3658975b5c62c511a2f1f22e4431154bec9b4c7b51b050bbc569acd4ad973685e5cfb92b78b0dfff507cab4c89b963c079e3e6b2a11f28ab18ad72e1ba5532406ed50b89067b1e241c69201ee10f061bbfbb27d4a73",
            dpHex = "52cc2da09c9e75e728ee3ddee345d14f941cccc88729453b8d6eab6e2aa7c71543a3048f905febf3384a77fa36b71576b6011a8e258782f155d8c6432ac0e598c932d1946fd901ba0681e06d88f2242a2501645cbff2d999673ef672eee4e2335cf80040e32a9af43d2286443cfb0aa57c3fccf5f116c4ac88b4de6294926a13",
            dqHex = "7c9dad39e0d560149448197f8895d58b80ad858a4b773785d077bbbf89714a72cb726838ec02c67dc6440633511cc0ff958f0d75dc25bb0b7391a96d42d803b768d41e7562a37035797800c8f5ef15b9fc4e475ac870705b5298c0c2584a7096ccb810e12f788b2ba17ff9acdef0bb2be266e3229231215792c4b8f23e762037",
            qinvHex = "459755d422085ef35cb4057afdaa4242ad9a8ca06cbb1d6854546e3e32e3537376f13e01ead3cfebeb233ec0beceec2c895fa8273a4cb7e674bc454c26c825ff34632537e14810c193a6afebbae3a2f13def63d8f4fdd3eee25de933ccadba755c85afcea93dd1a217f3f698b3508e5ef6eb028ea162a7d62cec91ff1540d2e3"
        )
    }

    @JvmStatic
    fun decrypt(ciphertext: ByteArray, isDk3: Boolean): ByteArray {
        require(ciphertext.size == 256) { "RSA ciphertext must be 256 bytes, got ${ciphertext.size}" }
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.DECRYPT_MODE, if (isDk3) dk3Key else ekpfsKey)
        val plain = cipher.doFinal(ciphertext)
        check(plain != null && plain.isNotEmpty()) { "RSA decrypt produced empty plaintext" }
        return plain
    }
}

object PkgExtractor {
    @Volatile
    var loadError: String? = null
        private set

    init {
        try {
            System.loadLibrary("bachata_pkg")
        } catch (t: Throwable) {
            loadError = "${t.javaClass.simpleName}: ${t.message}"
        }
    }

    @JvmStatic
    external fun nativeProbe(fd: Int): PkgProbeResult

    @JvmStatic
    external fun nativeExtract(
        fd: Int,
        outputDir: String,
        passcode: String?,
        listener: PkgProgressListener?
    ): PkgExtractResult

    @JvmStatic
    external fun nativeCancel()
}
