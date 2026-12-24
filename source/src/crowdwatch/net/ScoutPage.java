package crowdwatch.net;

/**
 * The page for the devices issued to scouts and response units, served at {@code GET /scout}.
 * <p>
 * Works in any phone browser on the venue network. The unit enters its ID once (kept on the
 * device). The page asks for the unit's task every 3 seconds and shows it in large type with
 * the walking route. On a new task, SOS or evacuation order the phone vibrates and beeps.
 * Buttons: Acknowledge, On scene, Resolved, and a red SOS button that sends the unit's own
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
<!DOCTYPE html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>
<title>CrowdWatch Scout</title>
<style>
body{font-family:system-ui,Arial,sans-serif;margin:0;background:#10202f;color:#fff}
header{padding:10px 14px;background:#1B3A5C;font-weight:600;display:flex;justify-content:space-between;gap:8px}
#setup,#main{padding:14px}#main{display:none}
input,button{font:inherit;padding:12px;border-radius:8px;border:0;width:100%%;box-sizing:border-box;margin:4px 0}
#task{border-radius:12px;padding:16px;margin:8px 0;background:#26394d;font-size:18px;line-height:1.4}
#task.CRITICAL{background:#8b1a1a}#task.HIGH{background:#9a5a00}#task.none{background:#26394d;color:#9fb3c8}
.row{display:grid;grid-template-columns:1fr 1fr 1fr;gap:6px}
.ack{background:#2e7d32;color:#fff}.scene{background:#1565c0;color:#fff}.done{background:#455a64;color:#fff}
#sos{background:#d50000;color:#fff;font-size:22px;font-weight:700;padding:18px;margin-top:14px}
#out{min-height:22px;color:#ffe082;margin:6px 0}#out div{margin-top:4px}#out .no{color:#ff9aa4;font-weight:700}#msgs{font-size:14px;color:#c8d6e5}#msgs div{border-bottom:1px solid #26394d;padding:6px 0}
#evac{display:none;background:#ff6f00;color:#000;font-weight:700;padding:12px;border-radius:8px;margin:8px 0}
#look div{background:#4a2a6b;border-radius:10px;padding:12px;margin:8px 0;font-size:16px}.found{background:#7c3aed;color:#fff;font-weight:700}
#foundTask{display:none}
#net,#wait{display:none;background:#d50000;color:#fff;font-weight:700;padding:12px;border-radius:8px;margin:8px 0}#net{background:#000;border:2px solid #ffd54f;color:#ffd54f}
#wait button{background:#fff;color:#7f0000;margin:10px 0 0}
#map{display:none;margin:8px 0}#map svg{direction:ltr;width:100%%;height:auto;border-radius:10px;background:#0b1322}
html[dir=rtl] body{font-family:Tahoma,'Noto Sans Arabic',system-ui,sans-serif}
</style><script src='/net.js'></script><script src='/i18n-server.js'></script><script src='/i18n.js'></script></head><body>
<header><span id='who'>CrowdWatch Scout</span><span id='state'></span><button data-lang-btn style='width:auto;padding:4px 10px;margin:0;background:#26394d;color:#fff'>العربية</button></header>
<div id='setup'><p>Enter your unit ID (and the scout key you were given) to start.</p><input id='uid' placeholder='Unit ID, e.g. A03' autocapitalize='characters'>%s
<button class='ack' data-act='start'>Start</button></div>
<div id='main'>
<div id='net'></div>
<button id='other' class='ack' data-act='other' style='display:none'>Open the standby server</button>
<div id='wait'><span id='waitText'></span><button data-act='drop'>Do not send it</button></div>
<div id='evac'></div>
<div id='task' class='none'>No task. Stand by.</div>
<div id='map'></div>
<button id='foundTask' class='found' data-act='found-task'>Person FOUND (I am with them)</button>
<div id='look'></div>
<div class='row'><button class='ack' data-act='ack'>Acknowledge</button><button class='scene' data-act='onscene'>On scene</button><button class='done' data-act='resolve'>Resolved</button></div>
<div id='out' class='srv'></div>
<button id='sos' data-act='sos'>SOS</button>
<button class='found' data-act='found-person'>I found someone who is lost</button>
<h3>Message to the control room</h3>
<textarea id='mtext' maxlength='300' placeholder='Write here' style='width:100%%;box-sizing:border-box;padding:10px;border-radius:8px;border:0;font:inherit;min-height:60px'></textarea>
<input id='mphoto' type='file' accept='image/*' capture='environment' style='background:#26394d;color:#fff'>
<button class='scene' data-act='send'>Send to the control room</button>
<h3>Where am I</h3>
<div class='row' style='grid-template-columns:2fr 1fr'><select id='here' style='padding:12px;border-radius:8px;font:inherit'></select><button class='ack' data-act='here'>I am here</button></div>
<div class='row' style='grid-template-columns:1fr 1fr'><button class='ack' data-act='duty-on'>Start duty</button><button class='done' data-act='duty-off'>End duty</button></div>
<h3>Messages</h3><div id='msgs'></div>
<button class='done' data-act='change-unit'>Change unit</button>
</div>
<script src='/scout.js'></script></body></html>
""".formatted(
                        needsKey
                                ? "<input id='key' type='password' placeholder='Device code or scout key' autocapitalize='characters'>"
                                : "");
    }
}
