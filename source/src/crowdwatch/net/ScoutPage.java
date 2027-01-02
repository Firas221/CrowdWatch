package crowdwatch.net;

/**
 * The page for the devices issued to scouts and response units, served at {@code GET /scout}.
 * <p>
 * Works in any phone browser on the venue network. The unit enters its ID once (kept on the
 * device). The page asks for the unit's task every 3 seconds and shows it in large type with
 * the walking route. Whatever the control room sends vibrates and beeps, and stands at the top until it is read.
 * Always on the screen: Acknowledge, On scene, Resolved, and a red SOS button that sends the unit's own
 * location as an SOS. Without a connection the page says so, and what was pressed is sent as soon as there is one.
 * <p>
 * The key field takes either the shared scout key or the phone's own device code (issued by an
 * officer for one unit; with a device code the phone can only act on that unit's tasks). The
 * page can be switched to Arabic (right to left) with the button in its header (see i18n.js).
 */
final class ScoutPage {
    // utility class, no instances
    private ScoutPage() {}

    /**
     * @param needsKey true if changes need the API key (the device then asks for it once)
     * @return the complete HTML page
     */
    static String page(boolean needsKey) {
        return """
<!DOCTYPE html><html lang='en'><head><meta charset='utf-8'>
<meta name='viewport' content='width=device-width,initial-scale=1,interactive-widget=resizes-content'>
<title>CrowdWatch Scout</title>
<style>
/* pulling the page down must not load it again: without a connection it would be gone, and SOS with it */
html{overscroll-behavior-y:contain;touch-action:manipulation}
body{font-family:system-ui,Arial,sans-serif;margin:0;background:#10202f;color:#fff}
[hidden]{display:none!important}
button,input,select,textarea{font:inherit;box-sizing:border-box;width:100%%;margin:4px 0;padding:12px;border:0;border-radius:8px}
button{min-height:48px;background:#26394d;color:#fff;cursor:pointer;-webkit-user-select:none;user-select:none;-webkit-touch-callout:none}
h3{margin:20px 0 4px}
/* always in sight at the top: who this is, and what keeps orders from being heard */
header{position:sticky;top:0;z-index:2;background:#1B3A5C}
.who{display:flex;justify-content:space-between;align-items:center;gap:8px;padding:8px 14px;font-weight:600;font-size:min(1em,4.4vw)}
.who button{width:auto;min-height:40px;margin:0;padding:4px 10px}
#sound,#unread,#other{margin:0;border-radius:0;font-weight:700}
#sound{background:#ffd54f;color:#000}#unread{background:#1d63d8}#unread.danger{background:#d50000;font-size:1.2rem}#other{background:#2e7d32}
#net{padding:8px 12px;border:2px solid #ffd54f;background:#000;color:#ffd54f;font-weight:700}
#setup,#main{padding:14px}
/* what is new comes first: that this unit must not go on, an evacuation, then a task nobody has acknowledged, then the news */
#main{display:flex;flex-direction:column}#trouble{order:-5}#task.new{order:-2}#task.stop,#task.called{order:-4}#evac{order:-3}#news{order:-1}
#trouble,#evac,#blocked,#news,#task,#look>div{margin:0 0 8px;padding:12px;border-radius:12px}
#blocked{background:#7f1d1d;color:#fff}
#trouble{background:#7f0000}
#evac{background:#ff6f00;color:#000;font-size:1.1rem;font-weight:700}#evac.leave{order:-4;background:#d50000;color:#fff}#evac button{background:#fff;color:#7f0000}
#news{background:#0d47a1;font-size:1.05rem;line-height:1.35}#news>div{margin-bottom:8px}
#news .LOOKOUT{display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:3;overflow:hidden}
#news button{background:#fff;color:#0d47a1;font-weight:700}
#task{padding:14px;background:#26394d;font-size:1.1rem;line-height:1.4}
#task.CRITICAL{background:#8b1a1a}#task.HIGH{background:#9a5a00}#task.none{color:#c8d6e5}#task button{background:#2e7d32}
#task .halt,#task .go{margin:0 0 10px;padding:10px;border-radius:8px;background:#ffd54f;color:#000;font-weight:700}#task .halt b,#task .go b{font-size:1.5rem}
#task .go{border:2px solid #fff;background:#1b5e20;color:#fff}
#task .call{margin:0 0 10px;padding:10px;border-radius:8px;background:#fff;color:#000;font-weight:700}#task.none .call{margin:0}
#map svg{display:block;direction:ltr;width:100%%;height:auto;max-height:45vh;border-radius:10px;background:#0b1322}#map{margin:0 0 8px}
#look>div{background:#4a2a6b}.found{background:#7c3aed;font-weight:700}
.row{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:6px}.row button{padding:8px 2px;font-size:min(1em,4.1vw)}
.ack{background:#2e7d32}.scene{background:#1565c0}.done{background:#455a64}
#msgs{font-size:.95rem;color:#c8d6e5}#msgs div{border-bottom:1px solid #26394d;padding:6px 0}
textarea{min-height:64px}#mphoto{background:#26394d;color:#fff}
/* always in sight at the bottom: the answers to a task, SOS, and what has become of what was pressed */
#bar{position:sticky;bottom:var(--under,0px);z-index:1;margin:14px -14px -14px;padding:6px 14px calc(8px + env(safe-area-inset-bottom,0px));background:#0b1722;border-top:1px solid #26394d}
#out{color:#ffe082}#out div{margin:2px 0}#out .no{color:#ff9aa4;font-weight:700}#out div:nth-last-child(n+4):not(.no){display:none}
#wait{margin:2px 0;padding:8px 10px;border-radius:8px;background:#d50000;font-size:.95rem;font-weight:700}
#wait button{min-height:36px;margin:6px 0 0;padding:4px;background:#fff;color:#7f0000}
#sos,#askYes{margin:4px 0 0;padding:12px;font-size:min(1.4rem,6.5vw);font-weight:700}
#sos,.red{background:#d50000}#sos.sent{background:#2e7d32}
#ack.due{outline:3px solid #ffd54f;outline-offset:1px}
/* or a finger that slips a little on SOS scrolls the page instead */
#bar button,#ask button{touch-action:none}
@media (max-height:480px) and (min-width:560px){#bar{display:grid;grid-template-columns:1fr 1fr;gap:0 6px}#out,#wait{grid-column:1/-1}#sos{margin:4px 0}}
/* the phone's keyboard is open: room to write in; SOS stays */
@media (max-width:559px) and (max-height:400px),(max-height:200px){header{position:static}#bar .row{display:none}}
/* a question of the page; its answer is where SOS is, so that pressing twice in the same place sends it */
#ask{position:fixed;top:0;right:0;bottom:var(--under,0px);left:0;z-index:3;display:flex;align-items:flex-end;background:rgba(0,0,0,.6)}
#ask form{box-sizing:border-box;width:100%%;max-height:100%%;overflow:auto;padding:14px 14px 0;border-radius:16px 16px 0 0;background:#1c2f42}
#askText{margin-bottom:8px;font-size:1.2rem;font-weight:700}#askYes{position:sticky;bottom:calc(8px + env(safe-area-inset-bottom,0px));margin-bottom:calc(8px + env(safe-area-inset-bottom,0px));background:#2e7d32}#askYes.red{background:#d50000}#askNo{margin-top:8px;background:#455a64}
html[dir=rtl] body{font-family:Tahoma,'Noto Sans Arabic',system-ui,sans-serif}
</style></head><body>
<header>
<div class='who'><span id='who'>CrowdWatch Scout</span><span id='state'></span><button data-lang-btn>العربية</button></div>
<div id='net' role='alert' hidden></div>
<button id='other' data-act='other' hidden>Open the standby server</button>
<button id='sound' data-act='sound' hidden>SOUND IS OFF: tap here to hear new orders</button>
<button id='unread' data-act='unread' hidden></button>
</header>
<div id='setup'>
<p>Enter your unit ID (and the scout key you were given) to start.</p>
<input id='uid' placeholder='Unit ID, e.g. A03' autocapitalize='characters' autocomplete='off' enterkeyhint='go'>%s
<button class='ack' data-act='start'>Start</button>
</div>
<div id='main' hidden>
<div id='trouble' hidden><div id='troubleText' class='srv'></div><button data-act='change-unit'>Change unit</button></div>
<div id='evac' hidden></div>
<div id='news' role='alert' hidden></div>
<div id='task' class='none'>No task. Stand by.</div>
<div id='blocked' role='status' hidden></div>
<div id='map' hidden></div>
<button id='foundTask' class='found' data-act='found-task' hidden>Person FOUND (I am with them)</button>
<div id='look'></div>
<button class='found' data-act='found-person'>I found someone who is lost</button>
<h3>Message to the control room</h3>
<textarea id='mtext' maxlength='300' placeholder='Write here'></textarea>
<input id='mphoto' type='file' accept='image/*' capture='environment' aria-label='Photo'>
<button class='scene' data-act='send'>Send to the control room</button>
<h3>Where am I</h3>
<div class='row' style='grid-template-columns:2fr 1fr'><select id='here' aria-label='Where am I'></select><button class='ack' data-act='here'>I am here</button></div>
<div class='row' style='grid-template-columns:1fr 1fr'><button class='ack' data-act='duty-on'>Start duty</button><button class='done' data-act='duty-off'>End duty</button></div>
<h3>Messages</h3><div id='msgs'></div>
<button class='done' data-act='change-unit'>Change unit</button>
<div id='bar'>
<div id='out' class='srv' role='status'></div>
<div id='wait' hidden><span id='waitText'></span><button data-act='drop'>Do not send it</button></div>
<div class='row'><button id='ack' class='ack' data-act='ack'>Acknowledge</button><button class='scene' data-act='onscene'>On scene</button><button class='done' data-act='resolve'>Resolved</button></div>
<button id='sos' data-act='sos'>SOS</button>
</div>
</div>
<div id='ask' role='dialog' aria-modal='true' aria-labelledby='askText' hidden>
<form id='askForm'><div id='askText'></div><div id='askFields'></div><button id='askNo' type='button' data-act='ask-no'>Cancel</button><button id='askYes' data-many></button></form>
</div>
<script src='/net.js'></script><script src='/i18n-server.js'></script><script src='/i18n.js'></script><script src='/scout.js'></script></body></html>
""".formatted(
                        needsKey
                                ? "<input id='key' type='password' placeholder='Device code or scout key' autocapitalize='characters' enterkeyhint='go'>"
                                : "");
    }
}
