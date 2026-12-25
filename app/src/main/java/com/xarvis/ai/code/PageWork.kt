package com.xarvis.ai.code

import org.json.JSONObject

/**
 * XARVIS Code's work on a web page, the parts that need no phone (26 Dec 2026, after Rex asked to test it and make it
 * perfect): carrying on when a brain was cut off, small edits instead of a whole new file, and the test that is run on
 * the page itself ([PageRunner] runs it in a hidden browser). Pure, unit-tested.
 */
object PageWork {
    // ---- a page longer than one answer ----

    /** Whether [html] stops in the middle. */
    fun cutOff(html: String): Boolean = !html.trimEnd().trimEnd('`').trimEnd().endsWith("</html>", ignoreCase = true)

    /** What to ask so the brain writes on from where it stopped. */
    fun goOn(html: String): String =
        "You were cut off in the middle of index.html. Here is the END of what you wrote so far:\n<<<\n" + html.takeLast(TAIL) +
            "\n>>>\nContinue from exactly that point. Reply with ONLY the rest of the file (don't repeat what's above, no explanation, no markdown fences), up to </html>."

    /** Puts the continuation behind what was there, without the piece a brain likes to repeat. */
    fun join(html: String, more: String): String {
        val head = html.trimEnd('\n', ' ', '`')
        var rest = more.trim('\n').removeSuffix("```").trimEnd()
        Regex("""^```[a-zA-Z]*\n""").find(rest)?.let { rest = rest.substring(it.range.last + 1) }
        // It started again from the top: that is the page (when it's complete).
        if (Regex("(?i)^\\s*(<!doctype|<html)").containsMatchIn(rest) && !cutOff(rest)) return rest
        val longest = minOf(TAIL, rest.length, head.length)
        for (n in longest downTo MIN_OVERLAP) if (head.regionMatches(head.length - n, rest, 0, n)) return head + rest.substring(n)
        return head + (if (html.endsWith("\n")) "\n" else "") + rest
    }

    // ---- the project's name ----

    /** The project a published address belongs to: https://rex.github.io/bricks/ → bricks. */
    fun projectIn(url: String): String? = Regex("""^https://[\w-]+\.github\.io/([\w.-]+)/?""").find(url)?.groupValues?.get(1)

    private val FILLER = setOf(
        "build", "make", "create", "write", "design", "develop", "code", "me", "a", "an", "the", "my", "please", "can", "you", "could", "i", "want", "need", "would", "like", "to",
        "new", "simple", "small", "nice", "web", "for", "with", "that", "which", "where", "and", "of", "in", "it", "xarvis", "hey",
    )

    /** A repository name from what was asked ("build a brick breaker game: …" → brick-breaker-game), not one of [taken]. */
    fun nameFor(request: String, taken: Collection<String>): String {
        val said = request.lowercase().split(Regex("""[:.,;!?\n]""")).firstOrNull { p -> words(p).any { it !in FILLER } }.orEmpty()
        val base = words(said).filter { it !in FILLER }.take(3).joinToString("-").take(40).trim('-').ifBlank { "web-app" }
        val used = taken.map { it.lowercase() }.toSet()
        return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { it !in used }
    }

    private fun words(s: String) = Regex("[a-z0-9]+").findAll(s).map { it.value }.toList()

    /** [page] with its own style sheets and scripts put inside it, so a project of several files can be tried in one go. */
    fun bundle(page: String, files: Map<String, String>): String {
        fun file(ref: String) = ref.takeIf { "//" !in it && !it.startsWith("data:") }?.substringBefore('?')?.removePrefix("./")?.trimStart('/')?.let { files[it] }
        val styled = Regex("""<link\b[^>]*>""", RegexOption.IGNORE_CASE).replace(page) { m ->
            val href = Regex("""href\s*=\s*["']([^"']+)""", RegexOption.IGNORE_CASE).find(m.value)?.groupValues?.get(1).orEmpty()
            if (!m.value.contains("stylesheet", true)) m.value else file(href)?.let { "<style>\n$it\n</style>" } ?: m.value
        }
        // Scripts that wait for the page (defer, module) or stand in the head go to its end, where the page is already there.
        val later = StringBuilder()
        val out = Regex("""<script\b([^>]*)>\s*</script>""", RegexOption.IGNORE_CASE).replace(styled) { m ->
            val src = Regex("""src\s*=\s*["']([^"']+)""", RegexOption.IGNORE_CASE).find(m.groupValues[1])?.groupValues?.get(1).orEmpty()
            val js = file(src) ?: return@replace m.value
            val module = Regex("""type\s*=\s*["']module""", RegexOption.IGNORE_CASE).containsMatchIn(m.groupValues[1])
            val tag = "<script${if (module) " type=\"module\"" else ""}>\n${js.replace("</script", "<\\/script", ignoreCase = true)}\n</script>"
            if (Regex("""\bdefer\b""", RegexOption.IGNORE_CASE).containsMatchIn(m.groupValues[1])) { later.append(tag).append('\n'); "" } else tag
        }
        if (later.isEmpty()) return out
        val end = out.lastIndexOf("</body", ignoreCase = true).takeIf { it >= 0 } ?: out.length
        return out.substring(0, end) + later + out.substring(end)
    }

    /** The style sheets and scripts [page] asks for that aren't among [files] (only its own, not those from the web). */
    fun missing(page: String, files: Set<String>): List<String> =
        Regex("""<(?:script\b[^>]*?\bsrc|link\b[^>]*?\bhref)\s*=\s*["']([^"'#?]+)""", RegexOption.IGNORE_CASE).findAll(page).map { it.groupValues[1] }
            .filter { "//" !in it && !it.startsWith("data:") }.map { it.removePrefix("./").trimStart('/') }
            .filter { (it.endsWith(".js") || it.endsWith(".css")) && it !in files }.distinct().toList()

    // ---- small edits ----

    /** How a brain may answer when a page exists already. */
    const val EDIT_FORMAT =
        "To change the existing page, reply with ONLY edit blocks, as many as needed, each exactly like this:\n" +
            "<<<OLD\n(the exact lines now in index.html, enough of them to be unique)\n===\n(the new lines in their place)\n>>>\n" +
            "Copy the old lines exactly. To add something, repeat a line next to it and put the new lines beside it. " +
            "Only when nearly everything changes, reply with the whole new index.html instead."

    data class Patched(val html: String, val made: Int, val problems: List<String>)

    /** The edits in [reply] made on [html]; null when the reply has none. */
    fun patch(html: String, reply: String): Patched? {
        val blocks = Regex("""<<<\s*OLD[ \t]*\n([\s\S]*?)\n?={3,}[ \t]*\n([\s\S]*?)\n?>>>""").findAll(reply).toList()
        if (blocks.isEmpty()) return null
        var now = html
        var made = 0
        val problems = ArrayList<String>()
        for (b in blocks) {
            val e = SelfEdit.apply(now, b.groupValues[1], b.groupValues[2])
            if (e.text != null) { now = e.text; made++ }
            else problems += "this edit couldn't be made (${e.problem}): ${b.groupValues[1].trim().lineSequence().firstOrNull().orEmpty().take(80)}"
        }
        return Patched(now, made, problems)
    }

    // ---- running it ----

    /** The page with a listener in front, which notes every error from the first line on. */
    fun watched(html: String): String {
        val at = Regex("(?i)<head[^>]*>").find(html)?.range?.last?.plus(1)
            ?: Regex("(?i)<html[^>]*>").find(html)?.range?.last?.plus(1) ?: Regex("(?i)<!doctype[^>]*>").find(html)?.range?.last?.plus(1) ?: 0
        return html.substring(0, at) + "<script>$LISTEN</script>" + html.substring(at)
    }

    private const val LISTEN =
        "(function(){var x=window.__x={e:[],f:0};function n(m){m=String(m).slice(0,220);if(x.e.length<12&&x.e.indexOf(m)<0)x.e.push(m)}" +
            "window.addEventListener('error',function(v){var t=v.target;if(t&&t!==window&&(t.src||t.href))n('could not load '+(t.src||t.href));" +
            "else n('JavaScript error: '+v.message+(v.lineno?' (line '+v.lineno+')':''))},true);" +
            "window.addEventListener('unhandledrejection',function(v){n('JavaScript error in a promise: '+(v.reason&&v.reason.message||v.reason))});" +
            "var c=console.error;console.error=function(){n('console error: '+Array.prototype.join.call(arguments,' '));c.apply(console,arguments)};" +
            "(function f(){x.f++;requestAnimationFrame(f)})();})();"

    /** Fills in what can be filled in and presses what can be pressed, like a person trying the page out. */
    const val TRY =
        "(function(){[].slice.call(document.querySelectorAll('input,textarea,select')).slice(0,12).forEach(function(e){try{var r=e.getBoundingClientRect();if(!r.width||e.disabled||e.readOnly)return;" +
            "var k=(e.type||'').toLowerCase();if(e.tagName=='SELECT'){if(!e.value&&e.options.length>1)e.selectedIndex=1}" +
            "else if(!e.value&&['number','tel'].indexOf(k)>=0)e.value='12';else if(!e.value&&['text','search','textarea',''].indexOf(k)>=0)e.value=e.inputMode=='decimal'||e.inputMode=='numeric'?'12':'Test';" +
            "else if(!e.value&&k=='date')e.value=new Date().toISOString().slice(0,10);else return;" +
            "['input','change'].forEach(function(t){e.dispatchEvent(new Event(t,{bubbles:true}))})}catch(q){}});" +
            "var b=[].slice.call(document.querySelectorAll('button,[onclick],[role=button],input[type=button],input[type=submit],a[href^=\"#\"]')).filter(function(e){" +
            "var r=e.getBoundingClientRect();return r.width>0&&r.height>0}).slice(0,14);" +
            "function p(e,x,y){['pointerdown','mousedown','pointerup','mouseup','click'].forEach(function(t){try{e.dispatchEvent(new (t.indexOf('pointer')==0?PointerEvent:MouseEvent)(t," +
            "{bubbles:true,cancelable:true,clientX:x,clientY:y,pointerId:1,view:window}))}catch(q){}})}" +
            "b.forEach(function(e,i){setTimeout(function(){var r=e.getBoundingClientRect();p(e,r.left+r.width/2,r.top+r.height/2)},i*90)});" +
            "setTimeout(function(){[].slice.call(document.querySelectorAll('canvas')).slice(0,2).forEach(function(c){var r=c.getBoundingClientRect();" +
            "[[.5,.5],[.3,.6],[.7,.4]].forEach(function(q){p(c,r.left+r.width*q[0],r.top+r.height*q[1])})})},1400);return b.length})()"

    /** What the page looks like after that, as JSON. */
    const val LOOK =
        "(function(){var x=window.__x||{e:[],f:0},d=document,b=d.body,o={errors:x.e,frames:x.f};" +
            "o.text=b?(b.innerText||'').trim().length:0;o.shown=b?b.querySelectorAll('canvas,svg,img,video,button,input').length:0;" +
            "o.wide=Math.round(d.documentElement.scrollWidth-window.innerWidth);" +
            "o.blank=[].slice.call(d.querySelectorAll('canvas')).filter(function(c){var r=c.getBoundingClientRect();if(r.width<120||r.height<120||!c.width)return false;" +
            // A small chart without data yet may be empty; a game's canvas may not.
            "if(r.width*r.height<.35*window.innerWidth*window.innerHeight&&o.text>40)return false;" +
            "var g=null;try{g=c.getContext('2d')}catch(q){}if(!g)return false;try{var s=null;for(var i=0;i<24;i++)for(var j=0;j<24;j++){" +
            "var p=g.getImageData(Math.floor((i+.5)*c.width/24),Math.floor((j+.5)*c.height/24),1,1).data.join();if(s===null)s=p;else if(s!==p)return false}return true}catch(q){return false}}).length;" +
            "o.small=[].slice.call(d.querySelectorAll('button')).filter(function(e){var r=e.getBoundingClientRect();return r.width>0&&(r.width<30||r.height<30)}).length;" +
            "var big=null;[].slice.call(d.querySelectorAll('canvas')).forEach(function(c){var r=c.getBoundingClientRect();if(r.width<120||r.height<60||!c.width||!c.height)return;" +
            "if(!big||r.width*r.height>big.a)big={a:r.width*r.height,w:Math.round(r.width),h:Math.round(r.height),cw:c.width,ch:c.height,fit:getComputedStyle(c).objectFit,t:(function(){try{var m=c.getContext('2d').getTransform();return Math.hypot(m.a,m.b)/Math.hypot(m.c,m.d)}catch(q){return 1}})()}});" +
            "if(big){if(big.fit==='fill'){var q=(big.w/big.h)/(big.cw/big.ch)*big.t;if(q>1.12||q<0.89)o.squashed=Math.round(100*q)}" +
            "if(o.text<500&&!d.querySelector('input[type=number],input[type=text],input:not([type]),select,textarea'))o.fills=Math.round(100*big.a/(window.innerWidth*window.innerHeight))}" +
            "return JSON.stringify(o)})()"

    /**
     * Puts a still picture in place of each canvas: a hidden browser leaves canvases out when it's drawn into a bitmap,
     * and the seeing brain then called a good game "completely empty" (26 Dec 2026). Answers how many couldn't be
     * copied (3D ones): then no picture is taken.
     */
    const val FREEZE =
        "(function(){var bad=0;[].slice.call(document.querySelectorAll('canvas')).forEach(function(c){var r=c.getBoundingClientRect();if(r.width<40||r.height<40||!c.width||!c.height)return;" +
            "var g=null;try{g=c.getContext('2d')}catch(q){}if(!g){bad++;return}try{var s=getComputedStyle(c),i=new Image();i.id=c.id;i.className=c.className;i.src=c.toDataURL();" +
            "['position','left','top','right','bottom','margin','display','zIndex','borderRadius','opacity','objectFit','flex'].forEach(function(k){i.style[k]=s[k]});" +
            "i.style.boxSizing='border-box';i.style.width=r.width+'px';i.style.height=r.height+'px';c.replaceWith(i)}catch(q){bad++}});return bad})()"

    /** The problems in [LOOK]'s answer, in words a brain can fix; null means the page never answered. */
    fun problems(json: String?): List<String> {
        if (json == null) return listOf("the page hangs: it never answered after loading (an endless loop?)")
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>()
        val errors = o.optJSONArray("errors")
        for (i in 0 until (errors?.length() ?: 0)) out += "when I ran it: " + errors!!.getString(i)
        if (o.optInt("text") == 0 && o.optInt("shown") == 0) out += "when I ran it, the screen stayed empty"
        if (o.optInt("blank") > 0) out += "when I ran it, the canvas stayed one plain colour: nothing is drawn"
        if (o.optInt("wide") > 8) out += "the page is ${o.optInt("wide")} px wider than a phone's screen: it must fit without scrolling sideways"
        if (o.optInt("small") > 0) out += "${o.optInt("small")} button(s) are smaller than 30 px: too small for a finger"
        o.optString("squashed").takeIf { it.isNotBlank() }?.let {
            out += "the picture is stretched (its width is $it % of what it should be against its height, so circles look like ovals): use ONE scale for both directions, set canvas.width/height from its getBoundingClientRect() times devicePixelRatio on load and on resize, and lay everything out from that size"
        }
        val fills = o.optInt("fills", 100)
        if (fills < 40) out += "the game's canvas fills only $fills % of the phone's screen and the rest is empty: let it fill the space between the top bar and the buttons (a tall playfield, held upright)"
        return out
    }

    /** What the seeing brain is asked about a picture of the page. */
    const val LOOK_AT =
        "You check a web app or game on a phone before it is published. You get what was asked for and a screenshot taken after its buttons were pressed by a robot " +
            "(so a menu, a pause or a game-over screen is normal). List only faults a person would clearly SEE in the picture: things squashed, cut off, overlapping, unreadable, " +
            "empty where something should be, or most of the screen unused. At most 3, one per line, each starting with \"- \" and saying what and where. " +
            "Don't guess about things you can't see and don't suggest new ideas. If nothing is clearly wrong, answer exactly: OK"

    /** The faults in the seeing brain's answer; empty for OK or anything that isn't a list. */
    fun seen(answer: String): List<String> =
        if (Regex("(?i)^\\W*ok\\b").containsMatchIn(answer)) emptyList()
        else answer.lines().map { it.trim() }.filter { it.startsWith("- ") || it.startsWith("* ") }.map { "in a screenshot of it: " + it.drop(2).trim().take(220) }.take(3)

    /** Lines in a [watched] page are the page's own lines (the listener sits on one line), so error lines fit. */
    fun line(html: String, problem: String): String {
        val n = Regex("""\(line (\d+)\)""").find(problem)?.groupValues?.get(1)?.toIntOrNull() ?: return problem
        val text = html.split("\n").getOrNull(n - 1)?.trim().orEmpty()
        return if (text.isBlank()) problem else "$problem: `${text.take(160)}`"
    }

    private const val TAIL = 1_500
    private const val MIN_OVERLAP = 12
}
