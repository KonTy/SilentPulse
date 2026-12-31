// Runs inside a web page that shows an AI answer, and asks the next question in the same conversation. Returns
// whether the page can take it. Until the page adds the new question, web_answer.js calls it stale.
//
// __CONFIG__ is replaced by {question, round, input, send}: the question, and selectors for one question with its
// answer, the text field and the button that sends it.
(function (config) {
    var input = document.querySelector(config.input);
    var rounds = document.querySelectorAll(config.round).length;
    if (!input || !rounds) return false;
    window.silentPulseRounds = rounds;

    // The page ignores a plain change of the value
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value').set.call(input, config.question);
    input.dispatchEvent(new Event('input', { bubbles: true }));

    // The button appears only after the page has noticed the text
    var tries = 0;
    (function send() {
        var button = document.querySelector(config.send);
        if (button && !button.disabled) button.click();
        else if (++tries < 30) setTimeout(send, 100);
    })();
    return true;
})(__CONFIG__)
