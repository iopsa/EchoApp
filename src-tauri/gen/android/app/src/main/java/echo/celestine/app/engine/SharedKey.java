package echo.celestine.app.engine;

import java.io.ByteArrayInputStream;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

/**
 * Shared EchoApp clone signing key (0.27.19, user decision
 * 2026-12-31: "Gass buatkan kunci bersama nya").
 *
 * Like App Cloner's shared "Test" key, ONE fixed keypair is
 * embedded in every EchoApp install, so clones keep updating
 * after EchoApp is uninstalled/reinstalled or moved to
 * another phone, fully offline, with no backup needed.
 * Certificate subject is CN=EchoApp.
 *
 * Honest tradeoff, accepted by the user after explanation:
 * this key is NOT secret. Anyone can extract it from the
 * EchoApp APK and sign updates for EchoApp clones. That is
 * the price of update-anywhere convenience, exactly as with
 * App Cloner. Do not claim secrecy for this material.
 *
 * The key is fixed forever: regenerating it would break
 * updates for every clone signed with it. Certificate dates
 * use GeneralizedTime (see SigningKeyFile), valid to 2077.
 */
public final class SharedKey {
    private SharedKey() {}

    private static final String KEY_B64 =
            "MIIEuwIBADANBgkqhkiG9w0BAQEFAASCBKUwggShAgEAAoIBAQChsWZQW3q/0YR0" +
            "w7FZz1cDkP80tILNT4QNbgTmI4ISkmMlmFdc2G1XXQKzNwigcOBKsLJSSXumPo0n" +
            "vQZNvbZaH8njDkoeWVjCBbeUn0uCFVFiNWsTFNTN8U6QXUAKawW4/KkkNUk6tSul" +
            "vc0i8z5Tdp5pCfH89djfYN0cPSFIaGcV0T9ogdNYzGPRzm7aot4Q+CMK9eJf5KNv" +
            "q+tUCr56kYsqmhuB932nI2BRvfPp8xKJrQuYvaDmukpDjAR/r7usrC7YT0KNuiHe" +
            "n8++DR8nrf0USmv0F74YnSp4Ji3bWQLw84OG8eg1GbVccLDVetipizus3znKdFSd" +
            "5oYQg3SZAgMBAAECggEACGK9zIpYBQF52f/pr1+VUtAm6i338Cuw7KzhaGmcRfgN" +
            "WA5s7nnjftHKMW733bFI8pq0Htgkh2hMVAylumutvMIUC3hq3+TQmXxoK1cxGHGg" +
            "V0RvtY1BpZ4fjdVmPDwVb4T8BS6VyguKFFYSAN9mYrf+ynILeKvr59bbVMr3UkzR" +
            "si7qYpZd5EbH0lRWq0AfACSRnPFyhvlJiCSvEEyd8l2eFddVlTtsbnBtHzydzkd7" +
            "WEgkEdEVwz6zHGPO9DPdIIa4I0CsTcaqW1hqrKFek5ZyE2i8dP3Pw6G4GyaMB6zV" +
            "WIViwXAyEoyS6IZxAX+8cbmazmDlR4Aa+YoG8RzG4QKBgQC/VSUuXezP+huaUdlb" +
            "+6m3Zkq+2Amqrpd1Lh5a8rbkAActK4pLDHX+T5rwM9cKd5PKVjzDRpE1hAPlmvAD" +
            "7eXn6kt/4fMm9yBijE3TJeBGomdKaJsdRBddt4PMOanzK/28HQqkxlkmHihlq/KO" +
            "LTjsr5MeezlKc/J09AlYPpuc4QKBgQDYV7dP7FAngLjISVRcoT8MClYwuhQEN8wv" +
            "3wnL69D1anu4p8N+WzM/WZPJpkIyA93uWoyRC3JbTIiqpGD2v7pX1unnAuCDrtsJ" +
            "+KkcSnFQZOMmyS+1SuTH8n6M/6+Xtyv5iH0KHJfagLeZ7X5eUH4bIQvy50/aKYqH" +
            "H+Edp0vWuQJ/Psexa4VmLtfiNsCkkYoCJitqWzSH93lSOSDo1O7PFADuWePvfLCa" +
            "BtgX/rkD1mtmEv448do1y1mF7dDo8GEfDvnRzCRXpHFyLuPapW3IKWUgf0nTm8a7" +
            "5ARTOq+xFBlbKF5fH7H1joxWtQW2kPBFvWPe4iGMquFgrP9mEY55gQKBgQDLAnS4" +
            "AO6uQvIir/0D9yOsbr62dsZ1ts5aVZdhzeWFheiXPIYMOhR669nsraEMQeit1DZ3" +
            "nSAwYD8Wsa1znjKEXt2as25u41QTpU07iPeQEzu8l6m3G5JXtkvej8f8PBx9ygBb" +
            "zr0IgyTGwr+ETVAosPf/dePOupCNf/LE2solsQKBgGNFTs/OHyVuHNX9bNE+Z6FY" +
            "g29PDW4HA2Uj7l3uwQu7hPm39HFn2X7dwBHpzUR+5Faoh3NYJjupzKF5fUkDQpWM" +
            "kXATOYuVpqJik4lS6UCTOhaoIe1VCzhkeDxsOWJESDLrGP07iNL4fArxGbPYqkFs" +
            "qTHh/fD89/fzDf+6BTHN";
    private static final String CERT_B64 =
            "MIICyjCCAbKgAwIBAgIIFvP03uhnGZ4wDQYJKoZIhvcNAQELBQAwEjEQMA4GA1UE" +
            "AwwHRWNob0FwcDAiGA8yMDI2MTIzMDAxMjcxNFoYDzIwNzcxMjMxMjM1OTU5WjAS" +
            "MRAwDgYDVQQDDAdFY2hvQXBwMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKC" +
            "AQEAobFmUFt6v9GEdMOxWc9XA5D/NLSCzU+EDW4E5iOCEpJjJZhXXNhtV10CszcI" +
            "oHDgSrCyUkl7pj6NJ70GTb22Wh/J4w5KHllYwgW3lJ9LghVRYjVrExTUzfFOkF1A" +
            "CmsFuPypJDVJOrUrpb3NIvM+U3aeaQnx/PXY32DdHD0hSGhnFdE/aIHTWMxj0c5u" +
            "2qLeEPgjCvXiX+Sjb6vrVAq+epGLKpobgfd9pyNgUb3z6fMSia0LmL2g5rpKQ4wE" +
            "f6+7rKwu2E9Cjboh3p/Pvg0fJ639FEpr9Be+GJ0qeCYt21kC8PODhvHoNRm1XHCw" +
            "1XrYqYs7rN85ynRUneaGEIN0mQIDAQABoyAwHjAMBgNVHRMBAf8EAjAAMA4GA1Ud" +
            "DwEB/wQEAwIHgDANBgkqhkiG9w0BAQsFAAOCAQEAdaWjxQ3gR2WTraK/ER/k4jpI" +
            "rdzqBA0vut0mFiZcoOb35bQcLrLHJy9suy2GbuoSHQ8VLoTxGgP8rYbMoDLemcHv" +
            "/IIFyVW3bTBF5FY2fhg2p6l6FQJPV/Hn99Y3zAvdTqOvEHyzzY30raQqflth598A" +
            "Dd+aYZhrGF6Urrnk9Lx84svLCEMdrTyGG2/0yqjAl/uC/Egg3Wp2qU1LiXAUhopo" +
            "+o15D+Bf50c48AnY+v1coLJcTP84xOhjxifkPH5c1QEBdjEzh2LUc+ES2zVwOvjB" +
            "HRBF9IO3iHG0ESBuRJG3ZP28knfd9LcquILXdsGI/WMl+mcWskbj1RKAg02WuQ==";

    private static SigningKeyFile.Holder cached;

    /** The one shared holder; same on every install. */
    public static synchronized SigningKeyFile.Holder holder()
            throws Exception {
        if (cached != null) return cached;
        PrivateKey key = KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(
                        Base64.getDecoder().decode(KEY_B64)));
        X509Certificate cert = (X509Certificate) CertificateFactory
                .getInstance("X.509").generateCertificate(
                        new ByteArrayInputStream(
                                Base64.getDecoder().decode(CERT_B64)));
        cached = new SigningKeyFile.Holder(key, cert);
        return cached;
    }
}
