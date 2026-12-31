// Runs inside a web page that shows an AI answer, and asks the next question in the same conversation. Returns
// whether the page can take it. Until the page adds the new question, web_answer.js calls it stale.
//
// __CONFIG__ is replaced by {question, round, input, send}: the question, and selectors for one question with its
// answer, the text field and the button that sends it.
(function (config) {
    var input = document.querySelector(config.input);
    if (!input || !document.querySelector(config.round)) return false;
    var id = window.silentPulseFollowUp = (window.silentPulseFollowUp || 0) + 1;
    window.silentPulseRounds = Infinity;

    // The page ignores a plain change of the value
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value').set.call(input, config.question);
    input.dispatchEvent(new Event('input', { bubbles: true }));

    // The button works only after the page has noticed the text and finished writing the previous answer
    var giveUpAt = Date.now() + 80000;
    (function send() {
        if (id !== window.silentPulseFollowUp) return;
        var button = document.querySelector(config.send);
        if (button && !button.disabled) {
            window.silentPulseRounds = document.querySelectorAll(config.round).length;
            button.click();
        } else if (Date.now() < giveUpAt) setTimeout(send, 100);
    })();
    return true;
})(__CONFIG__)
