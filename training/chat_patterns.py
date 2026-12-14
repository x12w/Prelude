# Small closed grammar. A source line can vote for a known combination, never
# supply a new spelling, name or arbitrary message to an installed keyboard.
def combinations():
    greetings = "早上 中午 上午 晚上 下午 周末 新年 春节 节日 生日 圣诞 中秋 五一 假期 元旦 过年 国庆 平安夜 情人节".split()
    courtesies = "谢谢 谢啦 感谢 不客气 没事 没关系 加油 祝福 恭喜 辛苦 麻烦 拜托 保重 抱抱 想你 喜欢 晚安 早安 你好 再见 拜拜 同乐 不错 可爱 厉害 羡慕 低调 可以 知道 收到 好的 好吧 对呀 是的 是啊 没有 没错 难怪 真的 当然 行吧 哈哈 开心 放心 放松 休息".split()
    particles = "啊 呀 哈 哦 呢 吧 啦 嘛 了 的".split()
    subjects = "我 你 他 她 我们 你们 大家 自己".split()
    verbs = "来 去 回去 回来 在 知道 觉得 看到 认识 想 喜欢 爱 等 记得 是 有 要 睡 吃 看 看看 说 这样 回家 见过 试试 同意 以为 可以 明白".split()
    states = "好 好看 好吃 甜 帅 漂亮 美 可爱 幸福 有趣 厉害 羡慕 开心 难过 感动 期待 累 烦 忙 饿 困 难 想你 喜欢".split()
    clauses = "想你 爱你 饿了 困了 睡了 来了 到了 回来 回家 知道 不知道 也是 不是 不会 可以 没有 真的 觉得 喜欢 同意 明白 看看 笑了 懂了 想知道".split()
    questions = "怎么 什么 在哪 哪里 为什么 这么 这么快 怎么样 多少 是谁 干嘛 干啥 在吗 还好 可以 是不是 能不能 好不好 对不对 有吗 真的 这个 那个 什么意思 没有 下班 吃饭".split()
    for a in greetings:
        for b in ("好", "快乐", "愉快", "好呀", "好啊"):
            yield a+b
    for a in courtesies:
        yield a+a
        for b in particles + ["你", "你们", "大家", "自己", "谢谢"]:
            yield a+b
    for a in subjects + ["今天", "现在", "刚刚", "明天", "还有", "原来", "希望", "怎么", "终于", "好像"]:
        for b in verbs + clauses + ["在干嘛", "在哪", "也是", "最棒", "等你", "先走", "没事", "辛苦", "到家", "还好"]:
            yield a+b
            for c in particles+["吗", "你", "我", "什么", "这个", "什么呀"]:
                yield a+b+c
            for c in ["也", "也不", "不", "没", "很", "真", "真的", "都", "就", "要", "又", "怎么", "还", "还在", "还没", "还不", "只", "想", "好", "是", "太"]:
                yield a+c+b
    for a in ["好", "很", "真", "太", "非常", "这么", "有点", "还是", "特别", "今天", "真是", "我好", "我也", "真的", "你真", "你最"]:
        for b in states:
            yield a+b
            for c in particles+["吗", "你", "你了", "了吧"]:
                yield a+b+c
    for a in questions + states + ["还不睡", "好", "快点", "等我", "吃了", "睡了", "醒了", "没事", "是吗", "好像", "这么晚", "不错", "放心", "辛苦", "对", "好久不见"]:
        yield a+a
        for b in particles + ["吗", "了吗", "了吧", "呢", "了呢", "了啊", "了呀", "了没", "的呀", "的啊"]:
            yield a+b
    for a in ["早点", "好好", "注意", "快去", "赶紧", "记得", "还没", "还不", "不想", "一起", "可以", "已经", "准备", "要", "正在", "在"]:
        for b in ["休息", "吃饭", "身体", "安全", "睡觉", "睡", "去", "来", "看看", "努力", "加油", "学习", "回家", "到了", "上班", "下班", "开学", "玩"]:
            yield a+b
            for c in ["了", "吧", "啊", "呀", "呢"]:
                yield a+b+c
    for a in ["好", "对", "是", "行", "嗯"]:
        for b in ["啊", "呀", "的", "吧", "哦", "啦", "呢"]:
            yield (a+b)*2
    for a in ["这", "那", "这样", "这样就", "那就", "这么", "这个", "那个", "说的", "那也", "这就", "真的", "说得"]:
        for b in ["好", "对", "没事", "可以", "可以有", "真的", "不是", "是", "很棒", "不好", "不知道", "有道理", "不错", "好吧", "好看", "可爱", "厉害", "棒", "行", "行了", "不一定", "必须的", "肯定的"]:
            yield a+b

    # Everyday requests and short answers. All pieces are fixed here, including
    # the endings. Public training data can vote only for an entire reply.
    answers = """
    可以 好的 好吧 好了 好呀 行吧 行了 当然 当然可以 就好 还好 还行 还可以 挺好 挺好的 很好 好多了
    没有 没事 没关系 没办法 没问题 没想到 没那么 没看见 没看到 没听过 没见过 没感觉 没有吧 没有啊
    真的 假的 确实 肯定 必须 一定 随便 难怪 原来 如此 不错 不好 不是 不会 不行 不用 不要 不敢
    不懂 不知道 不好说 不一定 看看 看到了 看过 听说 知道 知道了 明白 懂了 放心 收到 明天见 晚安
    太好了 太棒了 太晚了 这么早 这么晚 这么快 这么好 这么多 差不多 好久不见 好可惜 好辛苦 有意思
    在家 上班 下班 吃饭 吃过 吃完 起床 睡觉 睡着 睡醒 回家 出门 到家 回来 来了 去了 见面 走了
    怎么了 怎么办 怎么说 怎么会 怎么样 为什么 什么意思 什么情况 什么事 什么时候 哪个 哪里 多少 多久
    是吗 是嘛 是吧 对吧 对的 就是 是的 是啊 好像是 就这样 这样 这样子 那是 那就好 那好 那你呢
    谢谢你 谢谢啦 谢谢大家 别客气 不客气 辛苦了 等一下 等等 等我 加油 注意安全 早点睡 快去睡
    还有 也有 有的 有点 有空 好看 好吃 喜欢 厉害 漂亮 可爱 开心 羡慕 想你 想去 想看 笑死 期待
    """.split()
    for phrase in answers:
        yield phrase
        for ending in particles + ["吗", "么", "哇", "呗", "哟", "喔", "了吧", "了吗", "了么", "了呀", "了啊", "的吧", "的呀", "的呢", "的啊", "了没"]:
            yield phrase + ending
    for who in subjects + ["这", "那", "这就", "那就", "那我", "所以", "好像", "应该", "还是", "可能", "还", "也", "都", "真", "就", "才", "真的"]:
        for phrase in answers + states + clauses + questions:
            yield who + phrase
            for ending in ["了", "啊", "吗", "呢", "吧", "的", "呀", "啦"]:
                yield who + phrase + ending
    for who in ["我", "你", "他", "她", "我们", "你们"]:
        for modifier in ["也", "也要", "也没", "也不", "还", "还没", "真", "才", "就", "都", "又", "先", "刚", "都没", "会", "很", "有点", "好"]:
            for action in verbs + clauses + states + ["在家", "上班", "下班", "吃饭", "回去", "到家", "看见", "听说", "想去", "想看", "相信"]:
                yield who + modifier + action
                yield who + modifier + action + "了"
