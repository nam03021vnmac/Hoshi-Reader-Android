// Copyright © 2026 Antimony.
// SPDX-License-Identifier: GPL-3.0-or-later

(function() {
    const isLanguageCharacter = window.hoshiLanguageUtilities?.zh?.isCodePointChinese;
    // Like Yomitan, scan from the tapped character. Only words of spaced scripts rewind to their start.
    const ChineseSelectionLanguage = {
        isScanBoundary(char, selection) {
            return /^[\s\u3000]$/.test(char) ||
                selection.scanDelimiters.includes(char) ||
                (window.scanNonJapaneseText === false && !isLanguageCharacter?.(char.codePointAt(0)));
        },

        selectionStartForHit(hit, selection) {
            return selection.findSpacedWordStart(hit);
        },
    };

    window.hoshiSelectionLanguagePolicies = {
        ...window.hoshiSelectionLanguagePolicies,
        zh: ChineseSelectionLanguage,
    };
})();
