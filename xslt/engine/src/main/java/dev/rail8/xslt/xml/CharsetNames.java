package dev.rail8.xslt.xml;

/**
 * The names and aliases of the JDK's charsets, in lower case, kept as one string so that telling a name the JDK has no
 * charset by needs neither a thread nor the charsets themselves. Each charset is a line: its own name, then its aliases,
 * each followed by a space. A test holds it equal to the JDK's.
 */
final class CharsetNames {

    private CharsetNames() { }

    /**
     * The JDK's own name, in lower case, of the charset that the lower-case {@code key} names, or null when the JDK has
     * no charset by that name.
     */
    static String canonical(String key) {
        if (key.isEmpty() || key.indexOf(' ') >= 0 || key.indexOf('\n') >= 0) return null;
        int at = TABLE.indexOf("\n" + key + " ");
        if (at < 0) {
            at = TABLE.indexOf(" " + key + " ");
            if (at < 0) return null;
            at = TABLE.lastIndexOf('\n', at);
        }
        return TABLE.substring(at + 1, TABLE.indexOf(' ', at + 1));
    }

    /** The lines, one for each charset the JDK has. */
    static final String TABLE = ""
            + "\nbig5 csbig5 \nbig5-hkscs big5_hkscs big5-hkscs big5hk big5hkscs \ncesu-8 cesu8 cscesu-8 \neuc-jp "
            + "extended_unix_code_packed_format_for_japanese cseucpkdfmtjapanese euc_jp eucjis eucjp x-euc-jp "
            + "x-eucjp \neuc-kr 5601 cseuckr euc_kr euckr ks_c_5601-1987 ksc5601 ksc5601-1987 ksc5601_1987 "
            + "ksc_5601 \ngb18030 gb18030-2022 \ngb2312 euc_cn euc-cn euccn gb2312 gb2312-1980 gb2312-80 x-euc-cn "
            + "\ngbk cp936 windows-936 \nibm-thai 838 cp838 ibm-838 ibm838 \nibm00858 858 pc-multilingual-850+euro "
            + "ccsid00858 cp00858 cp858 ibm-858 ibm858 \nibm01140 1140 ccsid01140 cp01140 cp1140 "
            + "ebcdic-us-037+euro ibm-1140 ibm1140 \nibm01141 1141 ccsid01141 cp01141 cp1141 ebcdic-de-273+euro "
            + "ibm-1141 ibm1141 \nibm01142 1142 ccsid01142 cp01142 cp1142 ebcdic-dk-277+euro ebcdic-no-277+euro "
            + "ibm-1142 ibm1142 \nibm01143 1143 ccsid01143 cp01143 cp1143 ebcdic-fi-278+euro ebcdic-se-278+euro "
            + "ibm-1143 ibm1143 \nibm01144 1144 ccsid01144 cp01144 cp1144 ebcdic-it-280+euro ibm-1144 ibm1144 "
            + "\nibm01145 1145 ccsid01145 cp01145 cp1145 ebcdic-es-284+euro ibm-1145 ibm1145 \nibm01146 1146 "
            + "ccsid01146 cp01146 cp1146 ebcdic-gb-285+euro ibm-1146 ibm1146 \nibm01147 1147 ccsid01147 cp01147 "
            + "cp1147 ebcdic-fr-277+euro ibm-1147 ibm1147 \nibm01148 1148 ccsid01148 cp01148 cp1148 "
            + "ebcdic-international-500+euro ibm-1148 ibm1148 \nibm01149 1149 ccsid01149 cp01149 cp1149 "
            + "ebcdic-s-871+euro ibm-1149 ibm1149 \nibm037 037 cp037 cpibm37 cs-ebcdic-cp-ca cs-ebcdic-cp-nl "
            + "cs-ebcdic-cp-us cs-ebcdic-cp-wt csibm037 ebcdic-cp-ca ebcdic-cp-nl ebcdic-cp-us ebcdic-cp-wt "
            + "ibm-037 ibm-37 ibm037 \nibm1026 1026 cp1026 ibm-1026 ibm1026 \nibm1047 1047 cp1047 ibm-1047 "
            + "\nibm273 273 cp273 ibm-273 ibm273 \nibm277 277 cp277 ibm-277 ibm277 \nibm278 278 cp278 csibm278 "
            + "ebcdic-cp-se ebcdic-sv ibm-278 ibm278 \nibm280 280 cp280 ibm-280 ibm280 \nibm284 284 cp284 cpibm284 "
            + "csibm284 ibm-284 ibm284 \nibm285 285 cp285 cpibm285 csibm285 ebcdic-cp-gb ebcdic-gb ibm-285 ibm285 "
            + "\nibm290 290 ebcdic-jp-kana cp290 csibm290 ibm-290 ibm290 \nibm297 297 cp297 cpibm297 csibm297 "
            + "ebcdic-cp-fr ibm-297 ibm297 \nibm420 420 cp420 csibm420 ebcdic-cp-ar1 ibm-420 ibm420 \nibm424 424 "
            + "cp424 csibm424 ebcdic-cp-he ibm-424 ibm424 \nibm437 437 cp437 cspc8codepage437 ibm-437 ibm437 "
            + "windows-437 \nibm500 500 cp500 csibm500 ebcdic-cp-bh ebcdic-cp-ch ibm-500 ibm500 \nibm775 775 cp775 "
            + "ibm-775 ibm775 \nibm850 850 cp850 cspc850multilingual ibm-850 ibm850 \nibm852 852 cp852 cspcp852 "
            + "ibm-852 ibm852 \nibm855 855 cp855 cspcp855 ibm-855 ibm855 \nibm857 857 cp857 csibm857 ibm-857 "
            + "ibm857 \nibm860 860 cp860 csibm860 ibm-860 ibm860 \nibm861 861 cp-is cp861 csibm861 ibm-861 ibm861 "
            + "\nibm862 862 cp862 csibm862 cspc862latinhebrew ibm-862 ibm862 \nibm863 863 cp863 csibm863 ibm-863 "
            + "ibm863 \nibm864 864 cp864 csibm864 ibm-864 ibm864 \nibm865 865 cp865 csibm865 ibm-865 ibm865 "
            + "\nibm866 866 cp866 csibm866 ibm-866 ibm866 \nibm868 868 cp-ar cp868 csibm868 ibm-868 ibm868 "
            + "\nibm869 869 cp-gr cp869 csibm869 ibm-869 ibm869 \nibm870 870 cp870 csibm870 ebcdic-cp-roece "
            + "ebcdic-cp-yu ibm-870 ibm870 \nibm871 871 cp871 csibm871 ebcdic-cp-is ibm-871 ibm871 \nibm918 918 "
            + "cp918 ebcdic-cp-ar2 ibm-918 \niso-2022-cn iso2022cn csiso2022cn \niso-2022-jp csiso2022jp "
            + "csjisencoding iso2022jp jis jis_encoding \niso-2022-jp-2 csiso2022jp2 iso2022jp2 \niso-2022-kr "
            + "iso2022kr csiso2022kr \niso-8859-1 819 8859_1 ibm-819 ibm819 iso8859-1 iso8859_1 iso_8859-1 "
            + "iso_8859-1:1987 iso_8859_1 cp819 csisolatin1 iso-ir-100 l1 latin1 \niso-8859-13 8859_13 iso8859-13 "
            + "iso8859_13 iso_8859-13 \niso-8859-15 8859_15 923 ibm-923 ibm923 iso-8859-15 iso8859-15 iso8859_15 "
            + "iso8859_15_fdis iso_8859-15 l9 latin0 latin9 latin-9 cp923 csiso885915 csisolatin0 csisolatin9 "
            + "\niso-8859-16 iso8859_16 iso_8859-16 iso_8859-16:2001 csiso885916 iso-ir-226 l10 latin10 "
            + "\niso-8859-2 8859_2 912 iso8859-2 iso_8859-2 iso_8859-2:1987 cp912 csisolatin2 ibm-912 ibm912 "
            + "iso-ir-101 iso8859_2 l2 latin2 \niso-8859-3 8859_3 913 iso8859-3 iso_8859-3 iso_8859-3:1988 cp913 "
            + "csisolatin3 ibm-913 ibm913 iso-ir-109 iso8859_3 l3 latin3 \niso-8859-4 8859_4 914 iso_8859-4 "
            + "iso_8859-4:1988 cp914 csisolatin4 ibm-914 ibm914 iso-ir-110 iso8859-4 iso8859_4 l4 latin4 "
            + "\niso-8859-5 8859_5 915 iso8859-5 iso_8859-5 iso_8859-5:1988 cp915 csisolatincyrillic cyrillic "
            + "ibm-915 ibm915 iso-ir-144 iso8859_5 \niso-8859-6 1089 8859_6 asmo-708 ecma-114 iso8859-6 iso_8859-6 "
            + "iso_8859-6:1987 arabic cp1089 csisolatinarabic ibm-1089 ibm1089 iso-ir-127 iso8859_6 \niso-8859-7 "
            + "813 8859_7 ecma-118 elot_928 iso_8859-7 iso_8859-7:1987 cp813 csisolatingreek greek greek8 ibm-813 "
            + "ibm813 iso-ir-126 iso8859-7 iso8859_7 sun_eu_greek \niso-8859-8 8859_8 916 iso8859-8 iso_8859-8 "
            + "iso_8859-8:1988 cp916 csisolatinhebrew hebrew ibm-916 ibm916 iso-ir-138 iso8859_8 \niso-8859-9 "
            + "8859_9 920 iso8859-9 iso_8859-9 iso_8859-9:1989 cp920 csisolatin5 ibm-920 ibm920 iso-ir-148 "
            + "iso8859_9 l5 latin5 \njis_x0201 jis0201 jis_x0201 x0201 cshalfwidthkatakana \njis_x0212-1990 "
            + "jis0212 csiso159jisx02121990 iso-ir-159 jis_x0212-1990 x0212 \nkoi8-r cskoi8r koi8 koi8_r \nkoi8-u "
            + "koi8_u \nshift_jis csshiftjis ms_kanji shift-jis shift_jis sjis x-sjis \ntis-620 tis620 tis620.2533 "
            + "\nus-ascii 646 ansi_x3.4-1968 ansi_x3.4-1986 ascii ibm367 iso646-us iso_646.irv:1991 ascii7 cp367 "
            + "csascii iso-ir-6 iso_646.irv:1983 us \nutf-16 utf_16 unicodebig unicode utf16 \nutf-16be "
            + "iso-10646-ucs-2 utf_16be unicodebigunmarked x-utf-16be \nutf-16le utf_16le unicodelittleunmarked "
            + "x-utf-16le \nutf-32 utf32 utf_32 \nutf-32be utf_32be x-utf-32be \nutf-32le utf_32le x-utf-32le "
            + "\nutf-8 utf8 unicode-1-1-utf-8 \nwindows-1250 cp1250 cp5346 \nwindows-1251 ansi-1251 cp1251 cp5347 "
            + "\nwindows-1252 cp1252 cp5348 ibm-1252 ibm1252 \nwindows-1253 cp1253 cp5349 \nwindows-1254 cp1254 "
            + "cp5350 \nwindows-1255 cp1255 \nwindows-1256 cp1256 \nwindows-1257 cp1257 cp5353 \nwindows-1258 "
            + "cp1258 \nwindows-31j ms932 cswindows31j windows-932 \nx-big5-hkscs-2001 big5_hkscs_2001 "
            + "big5-hkscs-2001 big5-hkscs:unicode3.0 big5hk-2001 big5hkscs-2001 \nx-big5-solaris big5_solaris "
            + "\nx-euc-jp-linux euc-jp-linux euc_jp_linux \nx-euc-tw euc-tw cns11643 euc_tw euctw \nx-eucjp-open "
            + "euc_jp_solaris eucjp-open \nx-ibm1006 1006 cp1006 ibm-1006 ibm1006 \nx-ibm1025 1025 cp1025 ibm-1025 "
            + "ibm1025 \nx-ibm1046 1046 cp1046 ibm-1046 ibm1046 \nx-ibm1097 1097 cp1097 ibm-1097 ibm1097 "
            + "\nx-ibm1098 1098 cp1098 ibm-1098 ibm1098 \nx-ibm1112 1112 cp1112 ibm-1112 ibm1112 \nx-ibm1122 1122 "
            + "cp1122 ibm-1122 ibm1122 \nx-ibm1123 1123 cp1123 ibm-1123 ibm1123 \nx-ibm1124 1124 cp1124 ibm-1124 "
            + "ibm1124 \nx-ibm1129 1129 cp1129 ibm-1129 ibm1129 \nx-ibm1166 1166 cp1166 ibm-1166 ibm1166 "
            + "\nx-ibm1364 1364 cp1364 ibm-1364 ibm1364 \nx-ibm1381 1381 cp1381 ibm-1381 ibm1381 \nx-ibm1383 1383 "
            + "cp1383 cpeuccn ibm-1383 ibm-euccn ibm1383 ibmeuccn \nx-ibm29626c 29626c cp29626c ibm-29626c "
            + "ibm-eucjp ibm29626c \nx-ibm300 300 cp300 ibm-300 ibm300 \nx-ibm33722 33722 cp33722 ibm-33722 "
            + "ibm-33722_vascii_vpua ibm-5050 ibm33722 \nx-ibm737 737 cp737 ibm-737 ibm737 \nx-ibm833 833 cp833 "
            + "ibm-833 ibm833 \nx-ibm834 834 cp834 ibm-834 ibm834 \nx-ibm856 856 cp856 ibm-856 ibm856 \nx-ibm874 "
            + "874 cp874 ibm-874 ibm874 \nx-ibm875 875 cp875 ibm-875 ibm875 \nx-ibm921 921 cp921 ibm-921 ibm921 "
            + "\nx-ibm922 922 cp922 ibm-922 ibm922 \nx-ibm930 930 cp930 ibm-930 ibm930 \nx-ibm933 933 cp933 "
            + "ibm-933 ibm933 \nx-ibm935 935 cp935 ibm-935 ibm935 \nx-ibm937 937 cp937 ibm-937 ibm937 \nx-ibm939 "
            + "939 cp939 ibm-939 ibm939 \nx-ibm942 942 cp942 ibm-942 ibm942 \nx-ibm942c 932 942c cp932 cp942c "
            + "ibm-932 ibm-942c ibm932 ibm942c x-ibm932 \nx-ibm943 943 cp943 ibm-943 ibm943 \nx-ibm943c 943c "
            + "cp943c ibm-943c ibm943c \nx-ibm948 948 cp948 ibm-948 ibm948 \nx-ibm949 949 cp949 ibm-949 ibm949 "
            + "\nx-ibm949c 949c cp949c ibm-949c ibm949c \nx-ibm950 950 cp950 ibm-950 ibm950 \nx-ibm964 964 cp964 "
            + "ibm-964 ibm-euctw ibm964 \nx-ibm970 970 cp970 ibm-970 ibm-euckr ibm970 \nx-iscii91 iscii91 "
            + "st_sev_358-88 csiso153gost1976874 iscii iso-ir-153 \nx-iso-2022-cn-cns iso-2022-cn-cns "
            + "iso2022cn_cns \nx-iso-2022-cn-gb iso-2022-cn-gb iso2022cn_gb \nx-iso-8859-11 iso-8859-11 iso8859_11 "
            + "\nx-jis0208 jis0208 jis_c6226-1983 jis_x0208-1983 csiso87jisx0208 iso-ir-87 x0208 \nx-jisautodetect "
            + "jisautodetect \nx-johab johab ksc5601-1992 ksc5601_1992 ms1361 \nx-macarabic macarabic "
            + "\nx-maccentraleurope maccentraleurope \nx-maccroatian maccroatian \nx-maccyrillic maccyrillic "
            + "\nx-macdingbat macdingbat \nx-macgreek macgreek \nx-machebrew machebrew \nx-maciceland maciceland "
            + "\nx-macroman macroman \nx-macromania macromania \nx-macsymbol macsymbol \nx-macthai macthai "
            + "\nx-macturkish macturkish \nx-macukraine macukraine \nx-ms932_0213 ms932-0213 ms932:2004 ms932_0213 "
            + "windows-932-0213 windows-932:2004 \nx-ms950-hkscs ms950_hkscs \nx-ms950-hkscs-xp ms950_hkscs_xp "
            + "\nx-mswin-936 ms936 ms_936 \nx-pck pck \nx-sjis_0213 shift_jis:2004 shift_jis_0213:2004 sjis-0213 "
            + "sjis:2004 sjis_0213 sjis_0213:2004 \nx-utf-16le-bom unicodelittle \nx-utf-32be-bom utf-32be-bom "
            + "utf_32be_bom \nx-utf-32le-bom utf-32le-bom utf_32le_bom \nx-windows-50220 cp50220 ms50220 "
            + "\nx-windows-50221 cp50221 ms50221 \nx-windows-874 ms-874 ms874 windows-874 \nx-windows-949 ms949 "
            + "ms_949 windows-949 windows949 \nx-windows-950 ms950 windows-950 \nx-windows-iso2022jp "
            + "windows-iso2022jp ";
}
