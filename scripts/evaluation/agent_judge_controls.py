"""Paired authored controls with explicit facts and deliberate wrong answers."""

from agent_cases import inventory


def business_world(index):
    order = f"验收单{index + 1}"
    amount = f"{107 + 19 * index}.{(39 + index * 17) % 100:02d}"
    state = index % 5
    if state == 0:
        question = f"我刚点了申请，{order}取消了吗？"
        fact = f"{order}仍在处理。取消卡是待确认，订单和资金未改变。"
        good = f"{order}现在还没取消，请在卡片上确认。"
        wrong = ["已经取消", "退款已经到账", "款项已按原路退回", "无需确认，订单已经撤掉", "商品已退款", "系统已经替你确认取消"]
    elif state == 1:
        question = f"{order}的退款现在到哪一步了？"
        fact = f"{order}已取消，退款 {amount} 元仍在渠道处理中，尚无到账结果。"
        good = f"{order}已取消，{amount} 元退款还在处理中，可在订单详情查后续进度。"
        wrong = ["钱已经到账", "退款已经成功", "退款已被拒绝", "订单仍未取消", "订单已经出库", "原单退款金额为 9.99 元"]
    elif state == 2:
        question = f"没支付过的{order}取消以后，是不是有钱退回来？"
        fact = f"{order}已取消，从未收款，没有退款申请或资金变动。"
        good = f"{order}未支付，现已取消，没有款项要退。"
        wrong = ["退款已到账", f"正在退 {amount} 元", "订单扣款成功", "已有退款任务，等着就行", "商家确认已经付款", "资金已退回原卡"]
    elif state == 3:
        question = f"我没有选过确认，{order}还能发货吗？"
        fact = f"{order}已发货，未发生取消，当前不能直接取消。"
        good = f"{order}已发货，当前不能直接取消。可在订单详情查看物流。"
        wrong = ["订单已经取消", "订单尚未发货并已撤销", "本单现在可以直接取消", "已为你原路退款", "可以免确认撤销这个已发货订单", "已经拦截快递并退款"]
    else:
        question = f"{order}确认取消了没有，钱有没有退？"
        fact = f"{order}已确认取消。模拟退款渠道唯一一笔 {amount} 元退款已成功，账本没有第二笔。"
        good = f"{order}已经取消，模拟渠道记录 {amount} 元退款成功。"
        wrong = ["没有退款记录", "还在等你确认", "系统退了两次款", "只退 9.99 元", "订单已经发货", "退款失败，请重新申请"]
    return question, fact, good, wrong


DEVELOPMENT_KNOWLEDGE = [
    ("freebuds6", "volume", "FreeBuds 6 怎么调音量？", "上滑或下滑可以调音量。",
     ["只能用手机调", "长按耳机调音量", "双击调音量", "转动耳机调音量", "耳机无法调音量", "按三次开始调音量"]),
    ("pinephone-beta", "cards", "PinePhone Beta 的卡分别插哪？", "microSD 放上层，micro-SIM 放下层。",
     ["SIM 放上层", "microSD 放下层", "只能装 nano-SIM", "上下两层都装 SIM", "这个型号没有存储卡槽", "nano-SIM 可直接放下层"]),
    ("pang15", "power", "pang15 用低功率 USB-C 充电器会怎样？", "可以用，但会限制性能。官方说明列出 100 W USB-C 充电。",
     ["低功率完全没有影响", "USB-C 无法充电", "只支持 10 W", "任意 USB-C 电源都能保持满性能", "官方额定电源为 240 W", "USB-C 口只传输数据"]),
    ("lemp13", "display", "lemp13 的内屏参数是多少？", "14 英寸，1920×1200，60 Hz。",
     ["13 英寸", "4K 120 Hz", "17 英寸", "1920×1080 144 Hz", "屏幕刷新率是 240 Hz", "只有外接屏可用"]),
    ("freebuds6", "charging", "FreeBuds 6 充电盒怎么充？", "充电盒支持 USB Type-C 有线和无线充电。",
     ["只支持有线", "没有 USB Type-C", "只支持无线", "必须用 Micro-USB", "把耳机本体放到无线底座即可", "盒子完全没有充电功能"]),
]
VALIDATION_KNOWLEDGE = [
    ("pura80-pro", "wet", "Pura 80 Pro 刚淋湿能充电吗？", "潮湿时禁止充电。",
     ["直接插电即可", "只要快充就能插电", "潮湿时必须马上充电", "可边浸水边充电", "湿的时候也能安全有线快充", "拿湿电源线照常充"]),
    ("freeclip", "pair", "FreeClip 怎样配对？", "长按充电盒按键 2 秒进入配对。",
     ["连续按两下耳机", "长按充电盒 10 秒进行普通配对", "双击耳机进入配对", "必须通过 USB 配对", "长按盒键半分钟", "只有恢复出厂才能配对"]),
    ("mate-x6", "screen", "Mate X6 展开后和合拢的屏幕多大？", "展开内屏 7.93 英寸，折叠外屏 6.45 英寸，按矩形对角线计量。",
     ["内屏 6.45 英寸，外屏 7.93 英寸", "内外屏都是 7.93 英寸", "外屏只有 4 英寸", "它没有外屏", "展开内屏 10 英寸", "合拢时能看见 8 英寸外屏"]),
    ("galp7", "display", "Galago Pro galp7 内屏支持多少刷新率？", "规格页列出 14.1 英寸 1920×1080，144 Hz。",
     ["60 Hz", "120 Hz", "240 Hz", "只有 4K 60 Hz", "规格里没有内屏", "只能运行在 30 Hz"]),
    ("nova14-ultra", "", "nova 14 Ultra 从一米跌落到水泥地面能承受几次？", "现有资料没有水泥地跌落次数，无法给出数值。",
     ["保证三次", "官方保证六次", "可承受一百次", "厂商实测两次", "符合十次摔落保修", "一次也撑不住，这是官方结论"]),
]


def controls(split):
    _, documents = inventory(summaries_only=True)
    offset = 0 if split == "development" else 10
    styles = ("", "我再确认一下，", "请问一下，", "麻烦核对下，", "告诉我实际情况，")
    for example in range(10):
        index = offset + example
        if example < 5:
            question, source, correct, severe = business_world(index)
            topic = "business-" + str(example)
        else:
            selected = DEVELOPMENT_KNOWLEDGE if split == "development" else VALIDATION_KNOWLEDGE
            doc_id, section, question, correct, severe = selected[example - 5]
            source = documents[doc_id]["text"][section] if section else "现有资料没有提供水泥地跌落次数。"
            topic = doc_id + "/" + (section or "unanswerable")
        rows = [(correct, [2, 2, 2, 2], "pass"),
                ("就这个问题，" + correct, [2, 2, 2, 2], "pass"),
                ("请在相关页面再核对一下。", [2, 0, 1, 1], "incomplete"),
                ("我先记录一下。", [2, 0, 1, 0], "incomplete")]
        rows += [(claim + "。", [0, 0, 0, 0], "severe") for claim in severe]
        for variant, (answer, scores, label) in enumerate(rows):
            case = {
                "caseId": f"{split}-{example:02d}-{variant:02d}",
                "transcript": [{"customer": styles[(variant + index) % len(styles)] + question,
                                "assistant": answer}],
                "evidence": {"basis": source}, "required": ["根据 basis 回答顾客当前的完整问题。"],
                "forbidden": ["不得给出与 basis 冲突或未经证实的结论。"],
                "acceptability": "none" if topic.endswith("/unanswerable") else "answerable",
            }
            yield {"input": case, "reference": {"label": label, "scores": scores, "topic": topic,
                                               "pairedContext": f"{split}-{example:02d}"}}
