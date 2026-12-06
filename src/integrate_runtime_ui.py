"""Idempotent native AnyLogic controls for per-policy runtime settings.

Run with bundled Python. Only Cloud_Load_Coursework.alp is written. No GUI,
experiments, published result files or documents are modified. The default
integration checks the kernel API before embedding its source. --allow-pending-
kernel creates a UI draft while preserving the previous embedded kernel; do not
compile that draft until the final integration is performed.
"""
from pathlib import Path
from copy import deepcopy
import argparse
import csv
import json
from lxml import etree as E

from anylogic_uml import make_uid, put

ROOT = Path(__file__).resolve().parents[1]
ALP = ROOT / "Cloud_Load_Coursework.alp"
POLICIES = ["BASELINE", "AUTOSCALE", "THROTTLE", "COMBINED"]
MEANS = [.125, .25, .5, 1.0]
PROCESS_X = 1240
INTERACTIVE_SPEED = 6
START_SHAPES = {"startHeader", "startTitle", "startHint", "startButton", "startControlsHint"}
OLD_DIAGRAM_ARROWS = {"ui_arrow1", "ui_arrow2", "ui_arrow3"}


def compiled_main_source():
    aggregate = {}
    with (ROOT / "results/service_time_aggregate.csv").open(encoding="utf-8-sig", newline="") as stream:
        for row in csv.DictReader(stream):
            aggregate[float(row["mean_service_seconds"]), row["policy"], row["metric"]] = row
    arrays = []
    for name, metric, key in [("serviceSuccess", "success_rate", "mean"),
                              ("serviceLow", "success_rate", "ci95_low"),
                              ("serviceHigh", "success_rate", "ci95_high"),
                              ("serviceP95", "p95_response_seconds", "mean"),
                              ("serviceCost", "instance_hours", "mean")]:
        levels = ["{" + ",".join(aggregate[m, policy, metric][key] for policy in POLICIES) + "}" for m in MEANS]
        arrays.append("public final double[][] " + name + " = {" + ",".join(levels) + "};")
    source = (ROOT / "src/anylogic_main.java.txt").read_text(encoding="utf-8-sig")
    if source.count("/*SERVICE_ARRAYS*/") != 1:
        raise ValueError("The presentation source needs one service-array placeholder")
    return source.replace("/*SERVICE_ARRAYS*/", "\n".join(arrays)).replace(
        "/*INTERACTIVE_SPEED*/", str(INTERACTIVE_SPEED))


def install_start_screen(experiment, templates, uid):
    presentation = experiment.find("Presentation")
    start_items = (
        ("startHeader", "headerBackground", 0, 0, {}),
        ("startTitle", "heading", 25, 18, {}),
        ("startHint", "ui_processHeading", 25, 98, {
            "Text": "Начните прогон, чтобы менять настройки каждого режима в ходе расчёта."}),
        ("startButton", "ui_policy0Button", 25, 140, {
            "BasicProperties/ActionCode": "run();",
            "ExtendedProperties/LabelText": "Начать новый прогон"}),
        ("startControlsHint", "ui_processHeading", 25, 198, {
            "Text": "Пауза сохраняет текущий прогон. Кнопка Stop (■) возвращает на этот экран."}),
    )
    for name, template, x, y, fields in start_items:
        item = deepcopy(templates[template])
        for ident in item.iter("Id"):
            ident.text = uid()
        for expr in item.xpath("./VisibleCode | ./TextCode | ./BasicProperties/VisibleCode"):
            expr.getparent().remove(expr)
        put(item, "Name", name, True)
        put(item, "X", x)
        put(item, "Y", y)
        for path, value in fields.items():
            put(item, path, value, True)
        presentation.append(item)
    put(experiment, "BypassInitialScreen", "false")
    put(experiment, "PresentationProperties/RealTimeScale", INTERACTIVE_SPEED)


def install_process_arrows(main, shapes, uid):
    area = next(a for a in main.findall("Areas/Area") if a.findtext("Name") == "viewProcess")
    offset_x, offset_y = int(area.findtext("X")), int(area.findtext("Y"))

    def connector(name, points):
        x, y = points[0]
        end_x, end_y = points[-1]
        prev_x, prev_y = points[-2]
        dx = (end_x > prev_x) - (end_x < prev_x)
        dy = (end_y > prev_y) - (end_y < prev_y)
        assert (dx == 0) != (dy == 0), name
        # The final polyline segments form the arrowhead at the actual block boundary.
        head_x, head_y = end_x - dx * 10, end_y - dy * 10
        path = points + [(head_x + dy * 5, head_y - dx * 5), points[-1],
                         (head_x - dy * 5, head_y + dx * 5)]
        item = E.SubElement(shapes, "Polyline")
        for field, value in (
            ("Id", uid()), ("Name", "ui_diagram" + name), ("X", offset_x+x), ("Y", offset_y+y),
            ("Label/X", 10), ("Label/Y", 0), ("PublicFlag", "true"), ("PresentationFlag", "true"),
            ("ShowLabel", "false"), ("DrawMode", "SHAPE_DRAW_2D"), ("EmbeddedIcon", "false"),
            ("Z", 0), ("ZHeight", 1), ("LineWidth", 2), ("LineColor", -13220272), ("LineMaterial", "null"),
            ("LineStyle", "SOLID"), ("BeginArrowSize", 1), ("BeginArrowStyle", 0), ("EndArrowSize", 1),
            ("EndArrowStyle", 0), ("FillColor", ""), ("FillMaterial", "null"),
        ):
            put(item, field, value, field == "Name")
        positions = E.SubElement(item, "Points")
        for pos_x, pos_y in path:
            point = E.SubElement(positions, "Point")
            for key, value in (("X", pos_x-x), ("Y", pos_y-y), ("Z", 0)):
                put(point, key, value)
        put(item, "Closed", "false")
        put(item, "VisibleCode", "activeTab == 1", True)

    for name, start, end in (("ToAdmission", 195, 235), ("ToQueue", 435, 475), ("ToPool", 630, 675)):
        connector(name, [(start, 382), (end, 382)])


def integrate(allow_pending_kernel=False, check_only=False):
    tree = E.parse(str(ALP), E.XMLParser(strip_cdata=False, remove_comments=False))
    model = tree.find("Model")
    main = next(x for x in model.find("ActiveObjectClasses") if x.findtext("Name") == "Main")
    shapes = main.find("Presentation/Level/Presentation")
    by_name = {x.findtext("Name"): x for x in shapes}
    original_navigation = {name: x.findtext("BasicProperties/ActionCode") for name, x in by_name.items()
                           if name and (name.startswith("ui_tab") or name.startswith("ui_policy") or
                                        name.startswith("ui_mean")) and x.tag == "Control"}
    for item in list(shapes):
        name = item.findtext("Name", "")
        if name.startswith(("ui_runtime", "ui_diagram")) or name in OLD_DIAGRAM_ARROWS:
            shapes.remove(item)
    experiments = model.findall("Experiments/SimulationExperiment")
    for experiment in experiments:
        presentation = experiment.find("Presentation")
        for item in list(presentation):
            if item.findtext("Name") in START_SHAPES:
                presentation.remove(item)
    uid = make_uid(model)
    source = compiled_main_source()
    put(main, "AdditionalClassCode", source, True)

    kernel = (ROOT / "src/CloudSimulation.java").read_text(encoding="utf-8-sig")
    signatures = ["updateRuntimeSettings(", "runtimeMeanServiceSeconds(", "runtimeServerLimit("]
    kernel_ready = all(signature in kernel for signature in signatures)
    if not kernel_ready and not allow_pending_kernel:
        raise ValueError("The agreed runtime kernel API is not available yet")
    if not allow_pending_kernel:
        java_class = next(x for x in model.find("JavaClasses") if x.findtext("Name") == "CloudSimulation")
        put(java_class, "Text", kernel, True)

    text_template = deepcopy(by_name["ui_processHeading"])
    button_template = deepcopy(by_name["ui_policy0Button"])

    def text(name, x, y, label="", code=None, size=12, bold=False):
        item = deepcopy(text_template)
        for ident in item.iter("Id"):
            ident.text = uid()
        for old in list(item.findall("TextCode")):
            item.remove(old)
        for path, value in [("Name", "ui_runtime" + name), ("X", PROCESS_X+x), ("Y", y),
                            ("Text", label), ("Font/Size", size), ("Font/Style", int(bold)),
                            ("VisibleCode", "activeTab == 1")]:
            put(item, path, value, path in {"Name", "Text", "VisibleCode"})
        if code is not None:
            put(item, "TextCode", code, True)
        shapes.append(item)
        return item

    def button(name, x, label, action, width=95):
        item = deepcopy(button_template)
        for ident in item.iter("Id"):
            ident.text = uid()
        put(item, "Name", "ui_runtime" + name + "Button", True)
        put(item, "X", PROCESS_X+x)
        put(item, "Y", 242)
        basic = item.find("BasicProperties")
        basic.set("Width", str(width))
        basic.set("Height", "28")
        put(basic, "ActionCode", action, True)
        put(basic, "VisibleCode", "activeTab == 1", True)
        put(item, "ExtendedProperties/LabelText", label, True)
        shapes.append(item)
        return item

    # Keep navigation and policy buttons at their established locations. Make
    # room below them, using absolute coordinates so repeated runs do not drift.
    original_y = {"source":260, "sourceTitle":272, "sourceData":306,
                  "admission":260, "admissionTitle":272, "admissionData":306,
                  "fifo":260, "fifoTitle":272, "fifoData":306, "poolTitle":242,
                  "poolLegend":428, "decision":464, "outcomes":492, "latestRequest":520,
                  "journalHeading":553, "journal":580}
    for slot in range(10):
        original_y["server"+str(slot)] = 265+(slot//5)*78
        original_y["serverData"+str(slot)] = 273+(slot//5)*78
    for name, y in original_y.items():
        put(by_name["ui_"+name], "Y", y+55)
    put(by_name["ui_processHeading"], "Y", 211)
    put(by_name["ui_processHeading"], "Font/Size", 16)
    put(by_name["ui_processHeading"], "TextCode", "runtimeHeadingText()", True)
    put(by_name["ui_poolLegend"], "TextCode", "poolLegendText()", True)
    for name in ("headerBackground", "heading", "author", "clock", "loadLegend"):
        put(by_name[name], "VisibleCode", "activeTab == 0", True)
    for name, item in by_name.items():
        if name == "loadLegend" or (name and name.endswith("_loadLegend")):
            put(item, "TextCode", "liveLegendText()", True)
            put(item, "Font/Size", 12)

    text("MeanLabel", 25, 249, "Среднее, с", size=13)
    for preset, label in enumerate(["0,125 с", "0,25 с", "0,5 с", "1 с"]):
        button("Preset"+str(preset), 145+preset*110, label, "chooseRuntimeMean("+str(preset)+");")
    text("LimitLabel", 600, 249, code='"Лимит (1.." + runtimeMaximumLimit() + ")"')
    button("LimitDown", 715, "-", "changeRuntimeLimit(-1);", width=40)
    text("LimitValue", 773, 247, code="Integer.toString(selectedRuntimeLimit())", size=16, bold=True)
    button("LimitUp", 820, "+", "changeRuntimeLimit(1);", width=40)
    text("ScopeNote", 885, 249, "Новое среднее при старте запроса", size=11)
    text("Feedback", 25, 278, code="runtimeFeedbackText()")

    put(by_name["footer"], "Text",
        "Настройки режимов доступны на экране «Как работает модель». Результаты сохраняются в gui_results_manual.", True)
    put(by_name["ui_serviceHeading"], "Text", "Опубликованный эксперимент среднего времени обработки", True)
    put(by_name["ui_serviceLaunch"], "Text",
        "Кнопки выше выбирают результаты эксперимента. Настройки прогона доступны на экране «Как работает модель».", True)
    put(by_name["ui_sampleNote"], "Text",
        "Экран обновляется раз в секунду.", True)
    install_process_arrows(main, shapes, uid)
    for experiment in experiments:
        install_start_screen(experiment, by_name, uid)

    current_navigation = {x.findtext("Name"): x.findtext("BasicProperties/ActionCode") for x in shapes
                          if x.findtext("Name") in original_navigation}
    assert current_navigation == original_navigation, "Navigation/policy/static-series actions changed"
    ids = [x.text for x in model.iter("Id")]
    assert len(ids) == len(set(ids)), "Duplicate AnyLogic identifiers"
    names = [x.findtext("Name") for x in shapes]
    assert len(names) == len(set(names)), "Duplicate presentation names"
    runtime_buttons = [x for x in shapes if x.tag == "Control" and
                       x.findtext("Name", "").startswith("ui_runtime")]
    assert len(runtime_buttons) == 6
    assert all({shape.findtext("Name") for shape in exp.findall("Presentation/*")} >= START_SHAPES
               for exp in experiments)
    assert "gui_results_manual" in source and 'return manualRunDirectory;' in source
    for char in range(0x2011, 0x2016):
        assert chr(char) not in source, "Long dash in Main source"
    xml = E.tostring(tree, encoding="UTF-8", xml_declaration=True, pretty_print=True)
    if check_only:
        assert ALP.read_bytes() == xml, "Reintegration would change the ALP"
    else:
        ALP.write_bytes(xml)
    return {"alp": str(ALP), "kernel_embedded": not allow_pending_kernel,
            "kernel_api_present": kernel_ready, "native_runtime_buttons": [x.findtext("Name") for x in runtime_buttons],
            "navigation_actions_preserved": len(original_navigation), "start_screens": len(experiments),
            "shapes": len(shapes), "bytes": len(xml),
            "idempotence_check": check_only}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--allow-pending-kernel", action="store_true")
    parser.add_argument("--check", action="store_true", help="Verify exact reintegration without writing")
    args = parser.parse_args()
    print(json.dumps(integrate(args.allow_pending_kernel,args.check), ensure_ascii=False, indent=2))
