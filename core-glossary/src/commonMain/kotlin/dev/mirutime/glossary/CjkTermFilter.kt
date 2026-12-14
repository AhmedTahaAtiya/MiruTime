package dev.mirutime.glossary

/**
 * Small, dependency-free classifier for CJK glossary candidates.
 *
 * The extractor still proposes substrings; this filter is the boundary between
 * "recurring text" and "term". It intentionally rejects common nouns/particles
 * and keeps long phrases only when a category suffix says they are names,
 * places, organizations, techniques, ranks, or artifacts.
 */
object CjkTermFilter {
    private val ChineseStop = setOf(
        "时候", "时间", "目光", "身体", "实力", "能量", "众人", "弟子", "长老", "老师",
        "男子", "女子", "东西", "问题", "名字", "感觉", "脸色", "气息", "速度", "距离",
        "念头", "花费", "任务", "属性", "身份", "家族", "部落", "大会", "广场", "山洞",
        "酒楼", "声音", "身影", "手掌", "长剑", "长矛", "地方", "事情", "情况", "结果",
        "原因", "理由", "方法", "办法", "内容", "意思", "心情", "心中", "心里", "眼前",
        "面前", "身边", "身上", "体内", "全身", "面色", "眼神", "气势", "天赋", "势力",
        "奖励", "名额", "师姐", "师弟", "少女", "家伙", "小子", "公主", "陛下", "首领",
        "宗主", "阁主", "强者", "两人", "几人", "个人", "现在", "开始", "出现", "发现",
        "离开", "突破", "晋级", "修炼", "炼丹", "封印", "战斗", "大战", "拍卖", "沙漠",
        "帝都", "皇室", "身躯", "脸庞", "美眸", "小手", "黑色", "青色", "紫色",
        "七彩", "玄阶", "黄阶", "地阶", "天阶", "之上", "小说", "脚掌", "无法", "全都",
        "商城", "城市", "后山", "火焰", "小家伙", "谢谢", "闻言", "明白", "阳光", "安静",
        "凌空", "高阶", "和善", "专门", "种族", "铁石", "脚步",
        "没有", "什么", "修为", "小说", "自己", "天空", "上的", "这是", "了一", "不是",
        "王者", "白银", "黄金", "白金", "青铜", "工具", "拯救", "法",
        "这样", "起来", "好的", "开启", "怎么", "自然", "机会", "新手", "应该", "随着",
        "一道", "一声", "为的", "一处", "说了", "作为", "十年", "出来", "情节", "主角",
        "重伤", "遮掩", "树枝", "并没有", "来了", "位置", "产生", "也是", "少年",
        "的话", "顿时", "知道", "嘿嘿", "毕竟", "处于", "只要", "就是", "瀑布", "洞口",
        "连忙", "周围", "终于", "老者", "老翁", "少女",
        "支持", "解释", "时刻", "何况", "强横", "宗体验", "双眸", "沙罗等",
        "旋即", "有些", "之前", "虽然", "瞬间", "再次", "听到", "缓缓", "竟然", "感到",
        "直接", "似乎", "微微", "准备", "发生", "反而", "然后", "但是", "因此", "于是",
        "双腿", "范围", "高台", "主殿", "暴涌", "暴露",
        "狮王的",
    )
    private val JapaneseStop = setOf(
        "こと", "もの", "とき", "ところ", "ため", "よう", "そう", "これ", "それ", "あれ",
        "ここ", "そこ", "どこ", "わたし", "ぼく", "おれ", "あなた", "みんな", "さん", "ちゃん",
        "君", "様", "今日", "明日", "昨日", "時間", "世界", "感じ", "気持ち", "名前", "目",
        "手", "足", "体", "顔", "声", "心", "力", "方法", "場合", "必要", "可能", "大丈夫",
        "一番", "全部", "普通", "残念", "最初", "最後", "今回", "更新", "話", "問題", "部屋",
        "食事", "料理", "素材", "購入", "登録", "確認", "攻撃", "依頼", "討伐", "解体", "受付",
        "香り", "以上", "以下", "自分", "俺", "私", "彼", "彼女", "人", "方", "物", "事", "所",
        "中", "上", "下", "前", "後", "横", "隣", "間", "度", "回", "分", "秒", "年", "月", "日",
        "時", "円", "枚", "個", "匹", "子供", "大人", "男性", "女性", "店主", "店員", "生活",
        "準備", "行動", "説明", "情報", "価格", "値段", "料金", "出発", "到着", "移動", "戦争",
        "儀式", "状態", "設定", "画面", "利用", "注文", "入手", "判断", "予定", "予想", "記憶",
        "経験", "関係", "内容", "結果", "理由", "意味", "特徴", "効果", "能力", "性能", "程度",
        "種類", "数", "量", "一部", "全体", "半分", "他", "誰", "何", "どこ", "いつ", "なぜ",
        "どう", "とても", "ちょっと", "少し", "かなり", "もっと", "すでに", "まだ", "もう",
        "すぐ", "いつも", "たまに", "必ず", "きっと", "たぶん", "ダメ", "ホント", "デカ", "カード",
        "メンバー", "ステーキ", "シャンプー", "トリートメント", "チーズ", "カツ", "ハンバーグ",
        "ビール", "コーヒー", "パン", "フライパン", "カレー", "リーダー", "スピード", "バクバク",
        "フンッ", "マズ", "布団", "肉", "酒", "塩", "胡椒", "醤油", "ソース", "米", "麦", "野菜",
        "果物", "水", "空気", "光", "闇", "音", "匂い", "王国", "ランク", "レベル", "ステータス",
        "美味", "不味", "大丈夫", "本当", "普通", "一番", "全部", "残念",
    )
    private val ChineseSurnames = (
        "赵钱孙李周吴郑王冯陈褚卫蒋沈韩杨朱秦尤许何吕施张孔曹严华金魏陶姜戚谢邹喻柏水窦章云苏潘葛奚范彭郎鲁韦昌马苗凤花方俞任袁柳酆鲍史唐费廉岑薛雷贺倪汤滕殷罗毕郝邬安常乐于时傅皮卞齐康伍余元卜顾孟平黄和穆萧尹姚邵湛汪祁毛禹狄米贝明臧计伏成戴谈宋茅庞熊纪舒屈项祝董梁杜阮蓝闵席季麻强贾路娄危江童颜郭梅盛林刁钟徐邱骆高夏蔡田樊胡凌霍虞万支柯昝管卢莫经房裘缪干解应宗丁宣贲邓郁单杭洪包诸左石崔吉钮龚程嵇邢滑裴陆荣翁荀羊於惠甄曲家封芮羿储靳汲邴糜松井段富巫乌焦巴弓牧隗山谷车侯宓蓬全郗班仰秋仲伊宫宁仇栾暴甘钭厉戎祖武符刘景詹束龙叶幸司韶郜黎蓟薄印宿白怀蒲邰从鄂索咸籍赖卓蔺屠蒙池乔阴胥能苍双闻莘党翟谭贡劳逄姬申扶堵冉宰郦雍却璩桑桂濮牛寿通边扈燕冀郏浦尚农温别庄晏柴瞿阎充慕连茹习宦艾鱼容向古易慎戈廖庾终暨居衡步都耿满弘匡国文寇广禄阙东欧殳沃利蔚越夔隆师巩厍聂晁勾敖融冷訾辛阚那简饶空曾毋沙乜养鞠须丰巢关蒯相查后荆红游竺权逯盖益桓公"
            ).toSet()
    private val ChineseCompoundSurnames = setOf(
        "欧阳", "太史", "端木", "上官", "司马", "东方", "独孤", "南宫", "万俟", "闻人",
        "夏侯", "诸葛", "尉迟", "公羊", "赫连", "澹台", "皇甫", "宗政", "濮阳", "公冶",
        "太叔", "申屠", "公孙", "慕容", "仲孙", "钟离", "长孙", "宇文", "司徒", "鲜于",
        "司空", "闾丘", "子车", "亓官", "司寇", "巫马", "公西", "颛孙", "壤驷", "公良",
        "漆雕", "乐正", "宰父", "谷梁", "拓跋", "夹谷", "轩辕", "令狐", "段干", "百里",
        "呼延", "东郭", "南门", "羊舌", "微生", "梁丘", "左丘", "西门", "第五", "纳兰",
    )
    private val KoreanStop = setOf(
        "그것", "이것", "저것", "사람", "때문", "시간", "지금", "우리", "저희", "너희", "그들",
        "있었다", "없었다", "하였다", "됩니다", "합니다", "그리고", "하지만", "그러나", "때문에",
    )
    private val KoreanOrg = Regex("(왕국|제국|길드|교회|상회|학원|군단|부족|가문)$")
    private val KoreanPlace = Regex("(대륙|왕국|제국|도시|마을|산|숲|던전|신전|성)$")
    private val KoreanItem = Regex("(물약|마석|보석|검|방패|갑옷|반지|아이템|마법서|약초)$")
    private val KoreanTechnique = Regex("(마법|스킬|술|검술|마법진|소환|감정|저주|축복)$")
    private val KoreanTitle = Regex("(등급|계급|왕|황제|공작|백작|남작|기사|마스터|길드장)$")

    private val ChineseOrg = Regex("(宗|门|派|阁|殿|盟|帝国|王国|公会|商会|学院|军团|佣兵团|部落|家族|族)$")
    private val ChinesePlace = Regex("(山脉|大陆|森林|秘境|沙漠|平原|峡谷|城|山|谷|村|镇|市|州|都|王都|帝都|府)$")
    private val ChineseItem = Regex("(丹|符|甲|戒|晶|宝箱|剑|刀|枪|珠|鼎|草|药|散|杖|弓|箭|源)$")
    private val ChineseTechnique = Regex("(术|诀|功|法|掌|拳|步|身法|斗技|魔法|秘法|劲)$")
    private val ChineseTitle = Regex("(宗主|长老|弟子|老师|炼药师|首领|阁主|陛下|女王|公主|强者)$")
    private val ChineseConcepts = setOf("斗气", "斗技", "功法", "气运点", "系统", "灵核")

    /**
     * Open-class words that are frequent in every book of the genre and are not
     * terms. Kept deliberately small and language-generic: a longer list starts
     * eating genre vocabulary, and `isKnownTerm`/`isSuffixWord` still win over
     * it, so a real concept is never dropped.
     */
    private val ChineseGeneric = setOf(
        "女王", "先生", "小姐", "样子", "眉头", "师兄",
    )
    private val JapaneseGeneric = setOf(
        "イラスト", "ポイント", "ブックマーク", "ランキング", "ページ", "作者", "感想",
        "評価", "誤字", "報告",
    )
    private val KoreanGeneric = setOf(
        "목소리", "이야기", "미소", "얼굴", "표정", "학생들", "학생", "후후", "오빠", "머리",
        "시선", "사실", "생각", "대답", "순간", "아직", "다시", "정말", "역시", "그런",
        "이제", "오늘", "어른", "소녀", "남자", "여자", "아이", "아이들", "선생님", "고개", "마음",
    )

    private val JapaneseOrg = Regex("(魔族|人族|エルフ|ドワーフ|獣人|冒険者ギルド|商人ギルド|ギルド|教会|商会|学院|軍|団)$")
    private val JapanesePlace = Regex("(王国|帝国|大陸|迷宮|ダンジョン|王都|神殿|古代遺跡|遺跡|城|山|谷|森|森林|街|村|町|都)$")
    private val JapaneseItem = Regex("(金貨|銀貨|銅貨|鉄貨|大金貨|白金貨|ポーション|ミスリル|魔石|宝箱|ギルドカード|カード|剣|鎧|盾|薬|草|石|晶|珠|袋|箱|マント|バッグ|スマホ|ナイフ|パン|肉|酒|塩|胡椒|醤油|ソース|米|麦|フライパン)$")
    private val JapaneseCreature = Regex("(ゴブリン|フェンリル|スライム|ワイバーン|ドラゴン|オーク|グリフォン|リザード|ボア|サーペント|ジャイアント|フェニックス|タランチュラ|ウルフ|魔物|魔獣|従魔|精霊)$")
    private val JapaneseTechnique = Regex("(魔法|スキル|術|召喚|鑑定|加護|結界|神託|錬金|付与|強化|障壁|ファイヤーボール|ボール|ネットスーパー|アイテムボックス)$")
    private val JapaneseTitle = Regex("(ギルドマスター|冒険者|商人|勇者|魔王|女神|神|王|王妃|王子|姫|騎士|団長|店主|受付|従業員)$")
    private val JapaneseConcept = Regex("(ステータス|レベル|ランク|マナ|魔力)$")
    private val Katakana = Regex("^[\\u30A0-\\u30FFー]{2,10}$")
    private val HiraganaOnly = Regex("^[\\u3040-\\u309F]+$")

    private val BadStarts = "的了是在和与着过地得我你他她它这那其为把被将从到对于及或而并但却就才又也都还很太更最不一两几七八十百千万级默道说问答笑看望转叹喝吃打杀飞落冲退伸握松闭睁低响变成做用让给拿出进站坐走去要来想会能可应该已未曾正获开向然后拯救工具".toSet()
    private val BadEnds = "的了是在和与着过地得中上里为心身手眼口脚头脸声光点出来去出进开关起住掉完好多大高低温热冷新旧真假对错有不没就也都才又还更很太抬放看说道问笑望转叹喝吃打杀飞落冲退伸握松闭睁低响变成做用让给拿出站坐走去要来想会能可应该已未曾正此故肯作时处状从两所并抱答一二三四五六七八九十把被让给等".toSet()
    private val BadInner = "的了是在和与着过地得".toSet()

    private fun isWellFormed(s: String): Boolean {
        if (s.length > 10) return false
        if (s.any { it in BadInner }) return false
        if (s.first() in BadStarts) return false
        if (s.last() in BadEnds) return false
        return true
    }

    /**
     * Shape check for a statistically accepted candidate. Frequency decides
     * what is a term; this only rejects particles, fragments and glued
     * function characters. Category is a separate, optional display hint.
     */
    fun isViable(text: String, sourceLanguage: String? = null): Boolean {
        val s = text.trim()
        if (s.length !in 2..10) return false
        if (!s.any { it.isCjkLike() }) return false
        if (isStopWord(s, sourceLanguage) && !isSuffixWord(s, sourceLanguage)) return false
        if (isGenericNoun(s, sourceLanguage) && !isSuffixWord(s, sourceLanguage) &&
            !isKnownTerm(s, sourceLanguage)
        ) {
            return false
        }
        val lang = normalizeLanguageTag(sourceLanguage).substringBefore('-')
        if (!isWellFormed(s) && !(lang == "ja" && s.length in 3..4 && s.all { it in '\u4E00'..'\u9FFF' })) {
            return false
        }
        return true
    }

    /**
     * Closed domain vocabulary for xianxia-style settings. These are terms even
     * when a chapter mentions them once, which per-chapter frequency would
     * otherwise drop.
     */
    fun isKnownTerm(text: String, sourceLanguage: String? = null): Boolean {
        val s = text.trim()
        val lang = normalizeLanguageTag(sourceLanguage).substringBefore('-')
        if (lang == "ja" || lang == "ko") return false
        return s in ChineseConcepts
    }

    /** True when the string starts with a Chinese surname and has name length. */
    fun isSurnameLed(text: String): Boolean {
        if (text.length !in 2..3) return false
        if (ChineseCompoundSurnames.any { text.startsWith(it) }) return true
        return text.first() in ChineseSurnames
    }

    fun categoryOf(text: String, sourceLanguage: String? = null): TermCategory? {
        val s = text.trim()
        if (s.length < 2) return null
        val lang = normalizeLanguageTag(sourceLanguage).substringBefore('-')
        val hasCjk = s.any { it.isCjkLike() }
        if (!hasCjk) return null
        if (HiraganaOnly.matches(s)) return null
        if (s in JapaneseStop || s in ChineseStop) return null
        if (!isWellFormed(s) && !(lang == "ja" && s.length in 3..4 && s.all { it in '\u4E00'..'\u9FFF' })) return null

        if (lang == "ko" || s.any { it in '\uAC00'..'\uD7AF' }) {
            if (s in KoreanStop) return null
            return when {
                KoreanOrg.containsMatchIn(s) -> TermCategory.OTHER
                KoreanPlace.containsMatchIn(s) -> TermCategory.PLACE
                KoreanItem.containsMatchIn(s) -> TermCategory.ITEM
                KoreanTechnique.containsMatchIn(s) -> TermCategory.TECHNIQUE
                KoreanTitle.containsMatchIn(s) -> TermCategory.CHARACTER
                s.length in 2..4 && s.all { it in '\uAC00'..'\uD7AF' } -> TermCategory.CHARACTER
                else -> null
            }
        }

        if (lang == "ja" || s.any { it in '\u30A0'..'\u30FF' }) {
            if (s in JapaneseStop) return null
            when {
                JapaneseOrg.containsMatchIn(s) -> return TermCategory.OTHER
                JapanesePlace.containsMatchIn(s) -> return TermCategory.PLACE
                JapaneseItem.containsMatchIn(s) -> return TermCategory.ITEM
                JapaneseCreature.containsMatchIn(s) -> return TermCategory.OTHER
                JapaneseTechnique.containsMatchIn(s) -> return TermCategory.TECHNIQUE
                JapaneseTitle.containsMatchIn(s) -> return TermCategory.CHARACTER
                JapaneseConcept.containsMatchIn(s) -> return TermCategory.OTHER
                Katakana.matches(s) -> return TermCategory.CHARACTER
                lang == "ja" && s.length in 3..4 && s.all { it in '\u4E00'..'\u9FFF' } ->
                    return TermCategory.CHARACTER
            }
            return null
        }

        if (s in ChineseStop) return null
        when {
            ChineseOrg.containsMatchIn(s) -> return TermCategory.OTHER
            ChinesePlace.containsMatchIn(s) -> return TermCategory.PLACE
            ChineseItem.containsMatchIn(s) -> return TermCategory.ITEM
            ChineseTechnique.containsMatchIn(s) -> return TermCategory.TECHNIQUE
            ChineseTitle.containsMatchIn(s) -> return TermCategory.CHARACTER
            s in ChineseConcepts -> return TermCategory.OTHER
        }
        if (s.length in 2..4) {
            val compound = s.length >= 2 && s.substring(0, 2) in ChineseCompoundSurnames
            if (s.length == 4 && !compound) return null
            if (compound) return TermCategory.CHARACTER
            if (s.first() in ChineseSurnames) return TermCategory.CHARACTER
            if (s.endsWith("老") && s.length == 2) return TermCategory.CHARACTER
        }
        return null
    }

    private val ChineseCandidateStop = setOf("女王", "帝国", "宗门")

    fun isCandidateStop(text: String, sourceLanguage: String? = null): Boolean {
        val s = text.trim()
        if (isStopWord(s, sourceLanguage)) return true
        val lang = normalizeLanguageTag(sourceLanguage).substringBefore('-')
        if (lang == "ja") return false
        return s in ChineseCandidateStop
    }

    fun isSuffixWord(text: String, sourceLanguage: String? = null): Boolean =
        text in setOf("王国", "大陸", "大陆", "ギルド", "宗", "门", "派", "阁", "殿", "盟", "山脉", "城", "山", "谷", "术", "符", "丹", "甲", "戒", "晶", "劲", "诀", "功", "法", "族", "国")

    fun isStopWord(text: String, sourceLanguage: String? = null): Boolean {
        val s = text.trim()
        if (s.isEmpty()) return true
        val lang = normalizeLanguageTag(sourceLanguage).substringBefore('-')
        if (lang == "ko" || s.any { it in '\uAC00'..'\uD7AF' }) return s in KoreanStop
        if (lang == "ja" || s.any { it in '\u30A0'..'\u30FF' }) return s in JapaneseStop || HiraganaOnly.matches(s)
        return s in ChineseStop
    }

    fun isGenericNoun(text: String, sourceLanguage: String? = null): Boolean {
        val s = text.trim()
        if (s.isEmpty()) return false
        val lang = normalizeLanguageTag(sourceLanguage).substringBefore('-')
        return when {
            lang == "ko" || s.any { it in '\uAC00'..'\uD7AF' } -> s in KoreanGeneric
            lang == "ja" || s.any { it in '\u30A0'..'\u30FF' } -> s in JapaneseGeneric
            else -> s in ChineseGeneric
        }
    }
}
