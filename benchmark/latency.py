"""与聊天回放共用的逐键耗时读取和校验。"""


def measure(engine, case):
    keys = case['keys']
    nine = int(case['scheme'].startswith('t9'))
    raw = engine.ask('time', nine, '', keys)
    times = [int(t) for t in raw.split('\t')]
    if len(times) != len(keys) or min(times) < 0:
        raise ValueError(f"{case['id']} 每键耗时记录不全")
    return times
