package com.tjclp.fastmcp.testkit

/** A self-signed certificate for `hooks.test`, valid for 100 years, and its key. It protects
  * nothing: it exists so that the webhook clients can be tested against a TLS server.
  */
object TestTls:

  val Host = "hooks.test"

  val Certificate: String =
    """-----BEGIN CERTIFICATE-----
      |MIIBeDCCAR2gAwIBAgIUGD3vp9Teg1noxsO/59WDKRdQRawwCgYIKoZIzj0EAwIw
      |FTETMBEGA1UEAwwKaG9va3MudGVzdDAgFw0yNjEyMjMyMjIwNTlaGA8yMTI2MTEy
      |OTIyMjA1OVowFTETMBEGA1UEAwwKaG9va3MudGVzdDBZMBMGByqGSM49AgEGCCqG
      |SM49AwEHA0IABAkKhjNv75Fq4vnqCC2rDwa7uEuN4av1hwRU+PD2bQdA5b9VqSrd
      |zX1DoUceHFIVYsys2b385oTYm5+GNOez5dWjSTBHMB0GA1UdDgQWBBSjxY3U9mhi
      |BAuLXyEBt1innDwZzDAVBgNVHREEDjAMggpob29rcy50ZXN0MA8GA1UdEwEB/wQF
      |MAMBAf8wCgYIKoZIzj0EAwIDSQAwRgIhALI+0iwYKdOG12lTMB7+2rD0DPW88oyD
      |hy/pisf2ZDzfAiEAtmRhbJaDHjJ7/uJHslGMnX3t1OF1j7TsFYnzHOKYZUM=
      |-----END CERTIFICATE-----
      |""".stripMargin

  val PrivateKey: String =
    """-----BEGIN PRIVATE KEY-----
      |MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgMzTnBORbS880uVBR
      |EfBCVNfqGW+03sec9ck2rfI+FoehRANCAAQJCoYzb++RauL56ggtqw8Gu7hLjeGr
      |9YcEVPjw9m0HQOW/Vakq3c19Q6FHHhxSFWLMrNm9/OaE2JufhjTns+XV
      |-----END PRIVATE KEY-----
      |""".stripMargin
