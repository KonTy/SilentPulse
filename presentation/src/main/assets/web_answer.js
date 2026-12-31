// Runs inside a web page that shows an AI answer. Returns {stale, found, complete, blocks} as JSON, where every
// block is one paragraph, heading, list item or table row of the latest answer, in reading order.
//
// __CONFIG__ is replaced by {round, answer, complete}: selectors for one question with its answer (optional), for
// the answer's text, and for what the round matches once the answer is finished (optional).
(function (config) {
    var rounds = config.round ? document.querySelectorAll(config.round) : [];
    var round = config.round ? rounds[rounds.length - 1] : document;
    var answers = round ? round.querySelectorAll(config.answer) : [];
    var skip = 'button, script, style, svg, img, figure, video, audio, iframe, [role="button"], ' +
        '.inline-citation, .inline-citation-glue, .katex-html';
    var blockTags = /^(p|h[1-6]|li|blockquote|dt|dd|ul|ol|dl|div|section|article|details|summary)$/;
    var blocks = [];
    var current = '';

    function flush() {
        var text = current.replace(/[\u2060\u200b\ufeff]/g, '').replace(/\s+/g, ' ').trim();
        if (/[\p{L}\p{N}]/u.test(text)) blocks.push(text);
        current = '';
    }

    // Reads a node as part of the current block, and returns what it added
    function inline(node) {
        var before = current;
        current = '';
        [].forEach.call(node.childNodes, read);
        var text = current.replace(/\s+/g, ' ').trim();
        current = before;
        return text;
    }

    // "Battery, Phone A: 5 hours, Phone B: 7 hours", because a table is meaningless without its headings
    function table(node) {
        var headings = [];
        [].forEach.call(node.querySelectorAll('tr'), function (row, index) {
            var cells = [].map.call(row.children, inline);
            if (index === 0 && (cells.length > 2 || row.querySelector('th'))) { headings = cells; return; }
            current = cells.map(function (cell, column) {
                return column > 0 && cells.length > 2 && headings[column] && cell ? headings[column] + ': ' + cell : cell;
            }).filter(Boolean).join(cells.length > 2 ? ', ' : ': ');
            flush();
        });
    }

    function read(node) {
        if (node.nodeType === 3) { current += node.nodeValue; return; }
        if (node.nodeType !== 1 || node.matches(skip)) return;
        var tag = node.localName;
        if (tag === 'br') { current += ' '; return; }
        if (tag === 'pre') { flush(); current = 'Code example skipped.'; flush(); return; }
        if (tag === 'table') { flush(); table(node); return; }
        if (tag === 'math') {
            // The page holds every formula twice. Only its source can be turned into words.
            var source = node.querySelector('annotation');
            current += source ? ' \uE000' + source.textContent + '\uE001 ' : node.textContent;
            return;
        }
        var block = blockTags.test(tag);
        if (block) flush();
        [].forEach.call(node.childNodes, read);
        if (block) flush();
    }

    [].forEach.call(answers, function (answer) { read(answer); flush(); });
    return JSON.stringify({
        stale: !!window.silentPulseStale || rounds.length <= (window.silentPulseRounds || -1),
        found: answers.length > 0,
        complete: !!(config.complete && round && round.matches(config.complete)),
        blocks: blocks
    });
})(__CONFIG__)
