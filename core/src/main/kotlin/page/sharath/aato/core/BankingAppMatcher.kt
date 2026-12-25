package page.sharath.aato.core

import java.util.Locale

/**
 * Pure-JVM matcher identifying banking, UPI, payment, brokerage, and digital wallet apps that
 * commonly block or restrict users when an active Accessibility Service or floating overlay is present.
 *
 * Used strictly for Banking Compatibility protections (auto-hiding the floating orb and optional
 * auto-pausing of Screen Control) — never to override explicit user agent commands.
 */
object BankingAppMatcher {

    /** Known exact packages & prefixes across India, UAE/MENA, UK, EU, US, APAC, and global wallets. */
    private val KNOWN_EXACT_OR_PREFIXES: Set<String> = setOf(
        // India banking & UPI
        "com.snapwork.hdfc",
        "com.hdfcbank",
        "com.csam.icici.bank.imobile",
        "com.icicibank",
        "com.sbi.lotusintouch",
        "com.sbi.sbifreedomplus",
        "com.sbi.upi",
        "com.axis.mobile",
        "com.msf.kbank.mobile",
        "com.kotak",
        "com.phonepe.app",
        "com.google.android.apps.nbu.paisa.user",
        "net.one97.paytm",
        "in.org.npci.upiapp",
        "com.dreamplug.androidapp", // CRED
        "com.mobikwik_new",
        "com.freecharge.android",
        "com.nextbillion.groww",
        "com.zerodha.kite3",
        "com.zerodha.coin",
        "in.co.indusind",
        "com.bankofbaroda",
        "com.canarabank",
        "com.pnb",
        "com.yesbank",
        "com.idfcfirstbank",
        "com.federalbank",
        "com.rblbank",
        "com.unionbank",
        "com.bandhanbank",
        "com.payzapp",
        "com.jupiter.money",
        "com.epifi.paisa",
        "com.slice",
        // UAE & MENA banking / fintech
        "com.emiratesnbd",
        "com.enbd",
        "com.adcb",
        "com.mashreq",
        "ae.wio",
        "com.wio",
        "com.fab",
        "ae.fab",
        "com.dib",
        "ae.dib",
        "com.adib",
        "com.rakbank",
        "com.cbd",
        "com.alhilalbank",
        "com.eib",
        "com.liv",
        "ae.uaepass",
        "com.stcpay",
        "com.alrajhibank",
        "com.alahli",
        "com.snb",
        "com.qnb",
        "com.cbq",
        // UK & Europe banking / fintech
        "com.revolut.revolut",
        "co.uk.getmondo", // Monzo
        "com.starlingbank",
        "com.transferwise.android", // Wise
        "com.barclays",
        "com.hsbc",
        "com.grppl.android.shell.CMBlloydsTSB73", // Lloyds
        "com.grppl.android.shell.halifax",
        "com.rbs.mobile.android.natwest",
        "com.rbs.mobile.android.rbs",
        "uk.co.santander",
        "es.bancosantander",
        "de.number26.android", // N26
        "com.ing.mobile",
        "com.db.pwcc.dbmobile", // Deutsche Bank
        "de.dkb",
        "de.comdirect",
        "de.sparkasse",
        "com.bunq.android",
        "nl.abnamro",
        "nl.rabobank",
        "fr.bnpparibas",
        "mobi.societegenerale",
        "com.boursorama",
        "com.bbva",
        "com.unicredit",
        "com.intesasanpaolo",
        "com.klarna",
        "com.curve",
        // US & Americas banking / fintech
        "com.chase.sig.android",
        "com.infonow.bofa",
        "com.wf.wellsfargomobile",
        "com.citi.citimobile",
        "com.americanexpress.android",
        "com.konylabs.capitalone",
        "com.usbank.mobilebanking",
        "com.pnc.ecommerce.mobile",
        "com.tdbank",
        "com.schwab.mobile",
        "com.fidelity.android",
        "com.robinhood.android",
        "com.squareup.cash", // Cash App
        "com.venmo",
        "com.paypal.android.p2pmobile",
        "com.zellepay",
        "com.sofi.mobile",
        "com.onedebit.chime",
        "com.ally.MobileBanking",
        "com.discover.mobile",
        "com.nu.production", // Nubank
        "com.mercadopago.wallet",
        "com.itau",
        "com.bradesco",
        // APAC banking / wallets
        "com.dbs",
        "com.ocbc",
        "com.uob",
        "com.posb",
        "com.scb",
        "com.kasikorn",
        "com.bbl",
        "com.maybank",
        "com.cimb",
        "com.commbank",
        "org.westpac",
        "com.anz",
        "au.com.nab",
        "com.eg.android.AlipayGphone",
        "com.kakaobank",
        "viva.republica.toss",
        "com.gcash",
        "com.paymaya",
        // Crypto wallets & exchanges
        "com.coinbase.android",
        "com.binance.dev",
        "io.metamask",
        "com.wallet.crypto.trustapp",
        "app.phantom",
        "com.kraken.invest.app",
        "com.ledger.live",
        // Google Wallet / Samsung Pay
        "com.google.android.apps.walletnfcrel",
        "com.samsung.android.spay",
    )

    private val FALSE_POSITIVE_SUBSTRINGS = listOf(
        "powerbank",
        "soundbank",
        "wordbank",
        "bloodbank",
        "foodbank",
        "questionbank",
        "imagebank",
        "wallpaper",
        "game",
    )

    /** Segment tokens strongly indicative of a banking/financial app package name. */
    private val PACKAGE_SEGMENT_TOKENS = setOf(
        "bank",
        "banking",
        "netbanking",
        "mobilebanking",
        "mbanking",
        "ebanking",
        "ibanking",
        "imobile",
        "payzapp",
        "yono",
        "upi",
        "neobank",
        "finbank",
    )

    private val PACKAGE_SUBSTRING_SIGNALS = listOf(
        "mobilebanking",
        "netbanking",
        "internetbanking",
        "bankmobile",
        "bankapp",
        "payzapp",
        "citimobile",
        "wellsfargo",
        "emiratesnbd",
        "hdfcbank",
        "icicibank",
        "kotakbank",
        "axisbank",
        "yesbank",
        "indusind",
        "canarabank",
        "federalbank",
        "unionbank",
        "barclays",
        "santander",
        "rabobank",
        "sparkasse",
        "commerzbank",
        "deutschebank",
        "scotiabank",
        "maybank",
        "commbank",
        "kakaobank",
        "revolut",
    )

    fun isBuiltInMatch(packageName: String, appLabel: String = ""): Boolean {
        val pkg = packageName.trim().lowercase(Locale.ROOT)
        if (pkg.isEmpty()) return false
        if (pkg.startsWith("com.android.") || pkg == "android" || pkg.startsWith("page.sharath.aato")) {
            return false
        }
        if (FALSE_POSITIVE_SUBSTRINGS.any { pkg.contains(it) }) return false

        for (known in KNOWN_EXACT_OR_PREFIXES) {
            val k = known.lowercase(Locale.ROOT)
            if (pkg == k || pkg.startsWith("$k.")) return true
        }

        if (PACKAGE_SUBSTRING_SIGNALS.any { pkg.contains(it) }) return true

        val segments = pkg.split('.', '_', '-')
        if (segments.any { it in PACKAGE_SEGMENT_TOKENS }) return true

        val lbl = appLabel.trim().lowercase(Locale.ROOT)
        if (lbl.isNotEmpty() && FALSE_POSITIVE_SUBSTRINGS.none { lbl.contains(it) }) {
            val words = lbl.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
            if (words.any { it == "bank" || it == "banking" || it == "netbanking" || it == "upi" }) {
                return true
            }
        }
        return false
    }

    fun isProtected(
        packageName: String,
        appLabel: String = "",
        extraProtected: Set<String> = emptySet(),
        excluded: Set<String> = emptySet(),
    ): Boolean {
        val pkg = packageName.trim().lowercase(Locale.ROOT)
        if (pkg.isEmpty()) return false
        if (excluded.any { it.trim().equals(pkg, ignoreCase = true) }) return false
        if (extraProtected.any { it.trim().equals(pkg, ignoreCase = true) }) return true
        return isBuiltInMatch(pkg, appLabel)
    }
}
