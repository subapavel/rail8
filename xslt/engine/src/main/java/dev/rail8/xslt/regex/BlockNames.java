package dev.rail8.xslt.regex;

/**
 * The names of the Unicode blocks as the standards spell them in {@code \p{Is...}}: each block name of the Unicode
 * Character Database, version 16.0.0, with its spaces removed, and the three names of the XSD 1.0 table that Unicode has
 * since renamed ({@code Greek}, {@code CombiningMarksforSymbols}, {@code PrivateUse}).
 *
 * <p>The block names are Unicode data, from the file {@code Blocks.txt} of the Unicode Character Database:
 *
 * <pre>
 * UNICODE LICENSE V3
 *
 * COPYRIGHT AND PERMISSION NOTICE
 *
 * Copyright © 1991-2024 Unicode, Inc.
 *
 * NOTICE TO USER: Carefully read the following legal agreement. BY DOWNLOADING, INSTALLING, COPYING OR OTHERWISE USING
 * DATA FILES, AND/OR SOFTWARE, YOU UNEQUIVOCALLY ACCEPT, AND AGREE TO BE BOUND BY, ALL OF THE TERMS AND CONDITIONS OF
 * THIS AGREEMENT. IF YOU DO NOT AGREE, DO NOT DOWNLOAD, INSTALL, COPY, DISTRIBUTE OR USE THE DATA FILES OR SOFTWARE.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of data files and any associated
 * documentation (the "Data Files") or software and any associated documentation (the "Software") to deal in the Data
 * Files or Software without restriction, including without limitation the rights to use, copy, modify, merge, publish,
 * distribute, and/or sell copies of the Data Files or Software, and to permit persons to whom the Data Files or Software
 * are furnished to do so, provided that either (a) this copyright and permission notice appear with all copies of the
 * Data Files or Software, or (b) this copyright and permission notice appear in associated Documentation.
 *
 * THE DATA FILES AND SOFTWARE ARE PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT
 * LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT OF THIRD PARTY
 * RIGHTS.
 *
 * IN NO EVENT SHALL THE COPYRIGHT HOLDER OR HOLDERS INCLUDED IN THIS NOTICE BE LIABLE FOR ANY CLAIM, OR ANY SPECIAL
 * INDIRECT OR CONSEQUENTIAL DAMAGES, OR ANY DAMAGES WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN
 * AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF OR IN CONNECTION WITH THE USE OR
 * PERFORMANCE OF THE DATA FILES OR SOFTWARE.
 *
 * Except as contained in this notice, the name of a copyright holder shall not be used in advertising or otherwise to
 * promote the sale, use or other dealings in these Data Files or Software without prior written authorization of the
 * copyright holder.
 * </pre>
 */
final class BlockNames {

    private BlockNames() {}

    /** The names, separated by one space. */
    static final String NAMES =
            "BasicLatin Latin-1Supplement LatinExtended-A LatinExtended-B IPAExtensions SpacingModifierLetters "
            + "CombiningDiacriticalMarks GreekandCoptic Cyrillic CyrillicSupplement Armenian Hebrew Arabic Syriac "
            + "ArabicSupplement Thaana NKo Samaritan Mandaic SyriacSupplement ArabicExtended-B ArabicExtended-A "
            + "Devanagari Bengali Gurmukhi Gujarati Oriya Tamil Telugu Kannada Malayalam Sinhala Thai Lao Tibetan "
            + "Myanmar Georgian HangulJamo Ethiopic EthiopicSupplement Cherokee UnifiedCanadianAboriginalSyllabics "
            + "Ogham Runic Tagalog Hanunoo Buhid Tagbanwa Khmer Mongolian UnifiedCanadianAboriginalSyllabicsExtended "
            + "Limbu TaiLe NewTaiLue KhmerSymbols Buginese TaiTham CombiningDiacriticalMarksExtended Balinese Sundanese "
            + "Batak Lepcha OlChiki CyrillicExtended-C GeorgianExtended SundaneseSupplement VedicExtensions "
            + "PhoneticExtensions PhoneticExtensionsSupplement CombiningDiacriticalMarksSupplement "
            + "LatinExtendedAdditional GreekExtended GeneralPunctuation SuperscriptsandSubscripts CurrencySymbols "
            + "CombiningDiacriticalMarksforSymbols LetterlikeSymbols NumberForms Arrows MathematicalOperators "
            + "MiscellaneousTechnical ControlPictures OpticalCharacterRecognition EnclosedAlphanumerics BoxDrawing "
            + "BlockElements GeometricShapes MiscellaneousSymbols Dingbats MiscellaneousMathematicalSymbols-A "
            + "SupplementalArrows-A BraillePatterns SupplementalArrows-B MiscellaneousMathematicalSymbols-B "
            + "SupplementalMathematicalOperators MiscellaneousSymbolsandArrows Glagolitic LatinExtended-C Coptic "
            + "GeorgianSupplement Tifinagh EthiopicExtended CyrillicExtended-A SupplementalPunctuation "
            + "CJKRadicalsSupplement KangxiRadicals IdeographicDescriptionCharacters CJKSymbolsandPunctuation Hiragana "
            + "Katakana Bopomofo HangulCompatibilityJamo Kanbun BopomofoExtended CJKStrokes KatakanaPhoneticExtensions "
            + "EnclosedCJKLettersandMonths CJKCompatibility CJKUnifiedIdeographsExtensionA YijingHexagramSymbols "
            + "CJKUnifiedIdeographs YiSyllables YiRadicals Lisu Vai CyrillicExtended-B Bamum ModifierToneLetters "
            + "LatinExtended-D SylotiNagri CommonIndicNumberForms Phags-pa Saurashtra DevanagariExtended KayahLi Rejang "
            + "HangulJamoExtended-A Javanese MyanmarExtended-B Cham MyanmarExtended-A TaiViet MeeteiMayekExtensions "
            + "EthiopicExtended-A LatinExtended-E CherokeeSupplement MeeteiMayek HangulSyllables HangulJamoExtended-B "
            + "HighSurrogates HighPrivateUseSurrogates LowSurrogates PrivateUseArea CJKCompatibilityIdeographs "
            + "AlphabeticPresentationForms ArabicPresentationForms-A VariationSelectors VerticalForms "
            + "CombiningHalfMarks CJKCompatibilityForms SmallFormVariants ArabicPresentationForms-B "
            + "HalfwidthandFullwidthForms Specials LinearBSyllabary LinearBIdeograms AegeanNumbers AncientGreekNumbers "
            + "AncientSymbols PhaistosDisc Lycian Carian CopticEpactNumbers OldItalic Gothic OldPermic Ugaritic "
            + "OldPersian Deseret Shavian Osmanya Osage Elbasan CaucasianAlbanian Vithkuqi Todhri LinearA "
            + "LatinExtended-F CypriotSyllabary ImperialAramaic Palmyrene Nabataean Hatran Phoenician Lydian "
            + "MeroiticHieroglyphs MeroiticCursive Kharoshthi OldSouthArabian OldNorthArabian Manichaean Avestan "
            + "InscriptionalParthian InscriptionalPahlavi PsalterPahlavi OldTurkic OldHungarian HanifiRohingya Garay "
            + "RumiNumeralSymbols Yezidi ArabicExtended-C OldSogdian Sogdian OldUyghur Chorasmian Elymaic Brahmi Kaithi "
            + "SoraSompeng Chakma Mahajani Sharada SinhalaArchaicNumbers Khojki Multani Khudawadi Grantha Tulu-Tigalari "
            + "Newa Tirhuta Siddham Modi MongolianSupplement Takri MyanmarExtended-C Ahom Dogra WarangCiti DivesAkuru "
            + "Nandinagari ZanabazarSquare Soyombo UnifiedCanadianAboriginalSyllabicsExtended-A PauCinHau "
            + "DevanagariExtended-A Sunuwar Bhaiksuki Marchen MasaramGondi GunjalaGondi Makasar Kawi LisuSupplement "
            + "TamilSupplement Cuneiform CuneiformNumbersandPunctuation EarlyDynasticCuneiform Cypro-Minoan "
            + "EgyptianHieroglyphs EgyptianHieroglyphFormatControls EgyptianHieroglyphsExtended-A AnatolianHieroglyphs "
            + "GurungKhema BamumSupplement Mro Tangsa BassaVah PahawhHmong KiratRai Medefaidrin Miao "
            + "IdeographicSymbolsandPunctuation Tangut TangutComponents KhitanSmallScript TangutSupplement "
            + "KanaExtended-B KanaSupplement KanaExtended-A SmallKanaExtension Nushu Duployan ShorthandFormatControls "
            + "SymbolsforLegacyComputingSupplement ZnamennyMusicalNotation ByzantineMusicalSymbols MusicalSymbols "
            + "AncientGreekMusicalNotation KaktovikNumerals MayanNumerals TaiXuanJingSymbols CountingRodNumerals "
            + "MathematicalAlphanumericSymbols SuttonSignWriting LatinExtended-G GlagoliticSupplement "
            + "CyrillicExtended-D NyiakengPuachueHmong Toto Wancho NagMundari OlOnal EthiopicExtended-B MendeKikakui "
            + "Adlam IndicSiyaqNumbers OttomanSiyaqNumbers ArabicMathematicalAlphabeticSymbols MahjongTiles DominoTiles "
            + "PlayingCards EnclosedAlphanumericSupplement EnclosedIdeographicSupplement "
            + "MiscellaneousSymbolsandPictographs Emoticons OrnamentalDingbats TransportandMapSymbols AlchemicalSymbols "
            + "GeometricShapesExtended SupplementalArrows-C SupplementalSymbolsandPictographs ChessSymbols "
            + "SymbolsandPictographsExtended-A SymbolsforLegacyComputing CJKUnifiedIdeographsExtensionB "
            + "CJKUnifiedIdeographsExtensionC CJKUnifiedIdeographsExtensionD CJKUnifiedIdeographsExtensionE "
            + "CJKUnifiedIdeographsExtensionF CJKUnifiedIdeographsExtensionI CJKCompatibilityIdeographsSupplement "
            + "CJKUnifiedIdeographsExtensionG CJKUnifiedIdeographsExtensionH Tags VariationSelectorsSupplement "
            + "SupplementaryPrivateUseArea-A SupplementaryPrivateUseArea-B "
            + "Greek CombiningMarksforSymbols PrivateUse";
}
