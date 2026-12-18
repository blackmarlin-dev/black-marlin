package dev.blackmarlin.mail;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class HtmlTextTest {

    @Test
    void paragraphsLinesAndListsKeepTheirShape() {
        String html = """
            <!doctype html>
            <html><head><title>Welcome</title><style>p { color: red }</style></head>
            <body>
              <h1>Welcome,   Ada</h1>
              <p>Thanks for
                 signing up.<br>Here's what's next:</p>
              <ul><li>Verify your email</li><li>Invite your team</li></ul>
              <!-- tracking -->
              <script>alert(1)</script>
              <div>The Acme team</div>
            </body></html>
            """;
        assertEquals("""
            Welcome, Ada

            Thanks for signing up.
            Here's what's next:

            - Verify your email
            - Invite your team

            The Acme team""", HtmlText.of(html));
    }

    @Test
    void linksShowTheirAddressUnlessTheTextIsTheAddress() {
        assertEquals("Verify your email (https://acme.example/verify?t=a&b=1)",
            HtmlText.of("<a href=\"https://acme.example/verify?t=a&amp;b=1\">Verify <b>your</b> email</a>"));
        assertEquals("https://acme.example", HtmlText.of("<a href='https://acme.example/'>https://acme.example</a>"));
        assertEquals("acme.example", HtmlText.of("<a href=https://acme.example>acme.example</a>"));
        assertEquals("Write to help@acme.example", HtmlText.of("Write to <a href=\"mailto:help@acme.example\">help@acme.example</a>"));
        assertEquals("https://acme.example/x", HtmlText.of("<a href=\"https://acme.example/x\"><img src=\"cid:logo\"></a>"));
        assertEquals("Top", HtmlText.of("<a href=\"#top\">Top</a>"));
    }

    @Test
    void imagesBecomeTheirAltTextAndTablesTheirCells() {
        assertEquals("Acme\n\nItem Price\nTea £3.50",
            HtmlText.of("<img src=\"cid:logo\" alt=\"Acme\"><table><tr><th>Item</th><th>Price</th></tr>"
                + "<tr><td>Tea</td><td>&pound;3.50</td></tr></table>"));
    }

    @Test
    void charactersAreDecoded() {
        assertEquals("Tom & Jerry's “show” — 5 > 3 😀 &unknown;",
            HtmlText.of("Tom &amp; Jerry&#39;s &ldquo;show&rdquo;&nbsp;&mdash; 5 &gt; 3 &#x1F600; &unknown;"));
        assertEquals("a > b", HtmlText.of("<p title=\"x > y\">a &gt; b</p>"));
    }

    @Test
    void brokenHtmlStillGivesText() {
        assertEquals("Hello <world", HtmlText.of("<p>Hello <world"));
        assertEquals("plain text", HtmlText.of("plain text"));
        assertEquals("", HtmlText.of("<style>unclosed"));
    }
}
