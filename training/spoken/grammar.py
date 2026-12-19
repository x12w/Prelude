"""Closed inventory. A public training utterance may vote but cannot add a word."""

from itertools import product
from pathlib import Path
import re
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
from chat_patterns import combinations


def combine(*parts):
    for seq in product(*(p.split() for p in parts)):
        yield "".join(seq).replace("_", "")


def patterns():
    yield from combinations()
    tails = "_ 了 啊 吗 呢 吧 的 哦 啦 呀 嘛 啊哈 的啊 了吧 了吗 了啊 了呢 了呀 的呢 的吧 的呀 没"
    pronouns = "_ 我 你 他 她 我们 你们 他们"
    actions = """
        去 来 说 到 做 看 走 买 玩 懂 找 想 睡 听 吃 写 用 坐 等 喜欢 爱你 想你 记得 知道 觉得 认识
        起来 需要 看到 听到 看见 发现 试试 想想 试过 看看 明白 理解 习惯 了解 相信 听说 看完 加油
        吃饭 下班 上班 放假 考试 上学 上课 放学 睡觉 回家 出去 回来 起床 过来 到家 休息 出门 准备 出发
        在干嘛 在干什么 在忙 在家 有空 忙完 有时间 想去 要去 去过 吃过 忘了 哭了 想哭 吃完 睡着 起来
        受不了 说不定 没有 会 不会 可以 不可以 行 不行 确定 还好 还行 不懂 不知道 不觉得 在一起 一个人
        不喜欢 愿意 不愿意 敢 不敢 开心 高兴 难过 生气 激动 紧张 可爱 无聊 讨厌 好看 好玩 搞笑 厉害 漂亮
        无奈 无语 好笑 难受 羡慕 期待 奇怪 有意思 有用 在这里 舍得 没事 没关系 还在 回去 担心
    """
    yield from combine(pronouns, actions, tails)
    for prefix in [
        "我也 我都 我还 我还没 我已经 我也没 我又 我刚 我才 我就 我真的 我想 我很 我好 我怎么 我没 我不 我只 我怕 我觉得",
        "你也 你都 你还 你还没 你赶紧 你怎么 你就 你没 你不 你快 你先 你可以 你要 你不是 你是不是 你觉得 你说",
        "都 不要 不能 不想 刚 刚刚 已经 还没 现在 要 不用 可以 为什么 怎么 什么时候 还是 真的 那就 想想 只能 记得",
        "今天 明天 昨天 晚上 早上 最近 一会 一会儿 终于 以后 一直 一起 又 原来 好想 感觉",
    ]:
        yield from combine(prefix, actions, "_ 了 的 啊 呢 吗 吧")
    yield from combine(
        "_ 这 那 这样 那样 今天 真的 我觉得 我也觉得 我 我也 你 怎么",
        "太 好 特别 真 真是 有点 很 挺 不 太不 这么 那么 也太",
        "好 多 少 难 忙 热 冷 大 小 早 晚 累 困 烦 饿 快 慢 惨 可爱 有趣 伤心 无聊 幸福 开心 好看 漂亮 厉害 好吃 搞笑 好笑 辛苦 羡慕 喜欢 夸张",
        "_ 了 的 啊 呢 吧 的啊 了吧 了啊",
    )
    yield from combine(
        "你 我 那 这 就 就是 那是 那你 那我 那就 这样 所以 因为 现在 这个 那个 这也 他们 其实 感觉 不过 但是 如果 反正 还是",
        "是 也是 不是 就是 都是 只能 还有 也有 有没有 是不是 需要 应该 可以 没有 肯定 当然 好 还好 还行 真好 不错 好像 可以的 怎么办 怎么了 什么 真的 确实 喜欢 不知道 我知道 没事 放心 对 行 这样 啥意思",
        "_ 了 的 啊 哦 呢 吧 吗 啦 呀 的啊",
    )
    yield from combine(
        "好 好的 嗯 哈哈 哦 是 对 行 不会 可以 没有 真的吗 没事 不是 不用 谢谢 你好 没问题 是啊 那是",
        "好的 行 好 哈哈 哦 吧 我知道 我也觉得 我也是 我知道了 不知道 我没有 没有 真的 是的 是啊 谢谢 谢谢你 加油 没关系 没事",
    )


def inventory():
    blocked = (HERE.parents[1] / "prediction/exclusions.txt").read_text(encoding="utf-8").strip()
    reject = re.compile(blocked + r"|(.)\1\1")
    items = {s: 0 for s in patterns() if 3 <= len(s) <= 12 and not reject.search(s)}
    for row in (HERE / "phrases.txt").read_text(encoding="utf-8").splitlines():
        if not row or row.startswith("#"):
            continue
        kind, *words = row.split()
        for word in words:
            if not re.fullmatch("[一-鿿]{2,12}", word) or reject.search(word):
                raise ValueError(word)
            if items.get(word, 0):
                raise ValueError("duplicate authored phrase: " + word)
            items[word] = {"daily": 1, "casual": 2}[kind]
    return items
