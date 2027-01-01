package page.sharath.aato.core

import java.util.Locale

/**
 * Pure-JVM matcher identifying the full class of financial, banking, UPI, payment, brokerage,
 * government digital-ID, and authenticator/wallet apps that commonly restrict Accessibility
 * Services or floating overlays.
 *
 * Used strictly for Banking Compatibility protections (auto-hiding overlays, auto-pausing
 * sensitive services, and protected-app detection) — never to override explicit user agent actions.
 */
object BankingAppMatcher {

    /** Known exact packages & prefixes across MENA, India, APAC, UK, EU, US, and LATAM. */
    private val KNOWN_EXACT_OR_PREFIXES: Set<String> = setOf(
        // UAE & MENA banking, fintech, wallets & gov ID
        "com.emiratesnbd.android",
        "com.emiratesnbd",
        "com.enbd",
        "ae.enbd",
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
        "com.emiratesislamic",
        "com.liv",
        "com.sib",
        "com.nbf",
        "ae.uaepass",
        "ae.gov.icp",
        "com.stcpay",
        "com.alrajhibank",
        "com.alahli",
        "com.snb",
        "com.qnb",
        "com.cbq",
        "com.tabby",
        "co.tamara",
        "com.payit",
        "com.etisalat.wallet",
        "com.eand.money",
        // India banking, UPI, brokerage & gov ID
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
        "com.naviapp", // Navi UPI
        "money.super.payments", // super.money UPI
        "com.bharatpe.app",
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
        "com.digilocker.android",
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
        // APAC banking, wallets & gov ID (Singapore MAS-regulated banks, MY, TH, AU, KR, PH)
        "com.dbs",
        "com.ocbc",
        "com.uob",
        "com.posb",
        "sg.gov.ndi.singpass",
        "com.trustbank",
        "com.gxs",
        "com.maribank",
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
        // System wallets & authenticators
        "com.google.android.apps.walletnfcrel",
        "com.samsung.android.spay",
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator",
        "com.authy.authy",
        "com.duosecurity.duomobile",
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
        "paywall",
        "playback",
        "player",
    )

    /** Segment tokens strongly indicative of banking, finance, payment, wallet, or gov-ID apps. */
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
        "fintech",
        "enbd",
        "enbdx",
        "ocbc",
        "dbs",
        "uob",
        "singpass",
        "uaepass",
        "authenticator",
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
        "emiratesislamic",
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
        "alrajhi",
        "mashreq",
        "rakbank",
        "alhilal",
        "creditunion",
    )

    private val LABEL_BANKING_WORDS = setOf(
        "bank",
        "banking",
        "netbanking",
        "upi",
        "enbd",
        "enbdx",
        "wallet",
        "pay",
        "authenticator",
        "uaepass",
        "singpass",
    )

    fun isBuiltInMatch(
        packageName: String,
        appLabel: String = "",
        isFinanceCategory: Boolean = false,
    ): Boolean {
        val pkg = packageName.trim().lowercase(Locale.ROOT)
        if (pkg.isEmpty()) return false
        if (pkg.startsWith("com.android.") || pkg == "android" || pkg.startsWith("page.sharath.aato")) {
            return false
        }
        if (FALSE_POSITIVE_SUBSTRINGS.any { pkg.contains(it) }) return false
        if (isFinanceCategory) return true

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
            if (words.any { it in LABEL_BANKING_WORDS }) {
                return true
            }
        }
        return false
    }

    /**
     * Google Pay India (`com.google.android.apps.nbu.paisa.user`) and strict NPCI UPI apps that
     * run Play Services / DroidGuard Accessibility attestation during payments (GPay v356+ latches
     * an unsafe verdict until reboot or `am force-stop com.google.android.gms`).
     *
     * Auto-pausing aato immediately when these apps open while idle protects payments out of the
     * box even before the user configures On-Demand Mode, unless the user explicitly excluded the
     * app in Protected Apps.
     */
    const val GPAY_INDIA_PACKAGE = "com.google.android.apps.nbu.paisa.user"

    val STRICT_UPI_LATCH_PACKAGES: Set<String> = setOf(
        GPAY_INDIA_PACKAGE,
        "com.phonepe.app",
        "net.one97.paytm",
        "in.org.npci.upiapp",
        "com.dreamplug.androidapp",
        "com.mobikwik_new",
        "com.freecharge.android",
        "com.naviapp",
        "money.super.payments",
        "com.bharatpe.app",
        "com.payzapp",
        "com.jupiter.money",
        "com.epifi.paisa",
        "com.slice",
    )

    fun isStrictLatchApp(
        packageName: String,
        excluded: Set<String> = emptySet(),
    ): Boolean {
        val pkg = packageName.trim().lowercase(Locale.ROOT)
        if (pkg.isEmpty()) return false
        if (excluded.any { it.trim().equals(pkg, ignoreCase = true) }) return false
        return pkg in STRICT_UPI_LATCH_PACKAGES
    }

    fun isProtected(
        packageName: String,
        appLabel: String = "",
        extraProtected: Set<String> = emptySet(),
        excluded: Set<String> = emptySet(),
        isFinanceCategory: Boolean = false,
    ): Boolean {
        val pkg = packageName.trim().lowercase(Locale.ROOT)
        if (pkg.isEmpty()) return false
        if (excluded.any { it.trim().equals(pkg, ignoreCase = true) }) return false
        if (extraProtected.any { it.trim().equals(pkg, ignoreCase = true) }) return true
        return isBuiltInMatch(pkg, appLabel, isFinanceCategory)
    }
}
