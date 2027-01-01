package app.localcache.server

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response

object LoginPage {

    /** [next] has already been through [AdminAuth.landing]. */
    fun render(status: Response.IStatus, next: String, message: String? = null): Response {
        val error = message?.let { """<p class="err">$it</p>""" }.orEmpty()
        val body = """
<!DOCTYPE html>
<html lang="pt-BR">
<head>
  <meta charset="utf-8"/>
  <meta name="viewport" content="width=device-width, initial-scale=1"/>
  <title>Local Cache - Entrar</title>
  <style>
    body { font-family: system-ui, sans-serif; max-width: 360px; margin: 48px auto; padding: 0 16px;
           background: #0f1115; color: #e8eaed; }
    input, button { width: 100%; box-sizing: border-box; padding: 14px; border-radius: 8px;
                    font-size: 1.2rem; margin-top: 12px; }
    input { border: 1px solid #3c4043; background: #1a1d23; color: #e8eaed; letter-spacing: 0.3em; }
    button { border: 0; background: #8ab4f8; color: #0f1115; font-weight: 700; }
    .err { color: #f28b82; }
  </style>
</head>
<body>
  <h1>Local Cache</h1>
  <p>Digite o PIN que aparece na tela do app na TV.</p>
  $error
  <form method="POST" action="/login">
    <input type="hidden" name="next" value="$next">
    <input type="password" name="pin" inputmode="numeric" pattern="[0-9]{6}" maxlength="6"
           autocomplete="off" autofocus required aria-label="PIN">
    <button type="submit">Entrar</button>
  </form>
</body>
</html>
        """.trimIndent()
        return NanoHTTPD.newFixedLengthResponse(status, "text/html; charset=utf-8", body).apply {
            addHeader("Cache-Control", "no-store")
        }
    }
}
