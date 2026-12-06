"""Build the screens for comparison, live process and service-time experiments."""
from pathlib import Path
from copy import deepcopy
import csv
import json
from lxml import etree as E
from anylogic_uml import make_uid, put, set_experiment_parameter

ROOT = Path(__file__).resolve().parents[1]
PATH = ROOT / 'Cloud_Load_Coursework.alp'
POLICIES = ['BASELINE', 'AUTOSCALE', 'THROTTLE', 'COMBINED']
MEANS = [.125, .25, .5, 1.0]
OFFSETS = {0: (0, 0), 1: (1240, 0), 3: (1240, 920)}


def upgrade():
    tree = E.parse(str(PATH), E.XMLParser(strip_cdata=False, remove_comments=False))
    model = tree.find('Model')
    classes = model.find('ActiveObjectClasses')
    main = next(c for c in classes if c.findtext('Name') == 'Main')
    uid = make_uid(model)
    for c in list(classes):
        if c.findtext('Name') in {'ServerLifecycle', 'RequestLifecycle'}:
            classes.remove(c)
    for container in main.findall('EmbeddedObjects'):
        for child in list(container):
            if child.findtext('Name') == 'serverObserver':
                container.remove(child)
    for child in list(main.xpath('.//Presentation/*')):
        if child.findtext('Name', '').startswith('ui_') or child.findtext('Name') == 'serverObserver_presentation':
            child.getparent().remove(child)
    presentation = main.find('Presentation')
    level = presentation.find('Level')
    shapes = level.find('Presentation')
    for chart in list(presentation.findall('TimePlot')):
        presentation.remove(chart)
        shapes.append(chart)
    text_template = deepcopy(next(x for x in shapes.iter('Text') if x.find('Font') is not None))
    rect_template = deepcopy(next(shapes.iter('Rectangle')))
    for shape in shapes:
        if shape.findtext('Name') not in {'heading', 'author', 'clock', 'loadLegend', 'headerBackground'}:
            put(shape, 'VisibleCode', 'activeTab == 0', True)
    for name, y in [('heading', 14), ('author', 43)]:
        element = next(x for x in shapes if x.findtext('Name') == name)
        put(element, 'Y', y)
    put(next(x for x in shapes if x.findtext('Name') == 'headerBackground'), 'Height', 64)
    legend = next(x for x in shapes if x.findtext('Name') == 'loadLegend')
    put(legend, 'TextCode', '"Поток: 5 -> 15 -> 32 -> 12 -> 5 /с  |  SLO: ответ <= 2 с  |  средняя обработка: " + fmt(serviceMean,3) + " с  |  скорость сервера: " + fmt(1/serviceMean,1) + " /с"', True)
    clock = next(x for x in shapes if x.findtext('Name') == 'clock')
    put(clock, 'TextCode', '"Время: " + fmt(Math.min(time(),1800),0) + " / 1800 с  |  seed=" + runSeed + "  |  запуск сервера: " + fmt(startupDelay,0) + " с" + (resultsExported ? "  |  РАСЧЁТ ЗАВЕРШЁН" : "")', True)

    for old in main.findall('Areas'):
        main.remove(old)
    areas=E.SubElement(main,'Areas')
    for i, name in ((0, 'viewComparison'), (1, 'viewProcess'), (3, 'viewServiceTime')):
        area=E.SubElement(areas,'Area')
        for path,value in [('Id',uid()),('Name',name),('X',OFFSETS[i][0]),('Y',OFFSETS[i][1]),
                            ('Label/X',0),('Label/Y',-10),('PublicFlag','true'),
                            ('PresentationFlag','true'),('ShowLabel','true'),('Title',name),
                            ('Width',1120),('Height',800)]:
            put(area,path,value,path in {'Name','Title'})
    for native_class in model.findall('./JavaClasses/JavaClass'):
        if native_class.findtext('Name') == 'CloudSimulation':
            put(native_class, 'Text', (ROOT/'src/CloudSimulation.java').read_text(encoding='utf-8-sig'), True)
    aggregates = {}
    with (ROOT/'results/service_time_aggregate.csv').open(encoding='utf-8-sig', newline='') as stream:
        for row in csv.DictReader(stream):
            aggregates[float(row['mean_service_seconds']), row['policy'], row['metric']] = row
    arrays = []
    for name, metric, key in [('serviceSuccess','success_rate','mean'), ('serviceLow','success_rate','ci95_low'),
                              ('serviceHigh','success_rate','ci95_high'), ('serviceP95','p95_response_seconds','mean'),
                              ('serviceCost','instance_hours','mean')]:
        values = ['{' + ','.join(aggregates[m,p,metric][key] for p in POLICIES) + '}' for m in MEANS]
        arrays.append('public final double[][] ' + name + ' = {' + ','.join(values) + '};')
    code = (ROOT/'src/anylogic_main.java.txt').read_text(encoding='utf-8').replace('/*SERVICE_ARRAYS*/','\n'.join(arrays))
    put(main, 'AdditionalClassCode', code, True)
    put(main, 'StartupCode', 'initializeClouds();', True)
    # AnyLogic 8.9 Run Configuration exposes model inputs before a normal IDE run.
    run_configuration=model.find('RunConfiguration')
    put(run_configuration,'ModelTimeProperties/FinalTime',86400)
    inputs=run_configuration.find('Inputs')
    if inputs is None:
        inputs=E.SubElement(run_configuration,'Inputs')
    for existing in list(inputs):
        if existing.findtext('InputReference/ItemName')=='serviceMean':
            inputs.remove(existing)
    service_input=E.SubElement(inputs,'RunConfigurationInput')
    for path,value in [('Id',uid()),('Name','Среднее время обработки, с'),
                       ('InputReference/PackageName','cloud_load_coursework'),
                       ('InputReference/ClassName','Main'),('InputReference/ItemName','serviceMean')]:
        put(service_input,path,value,path!='Id')

    def clone(template, name, x, y, tab=None):
        element = deepcopy(template)
        for ident in element.iter('Id'):
            ident.text = uid()
        for tag in ['TextCode','VisibleCode','FillColorCode','ColorCode','OnClickCode']:
            for old in list(element.findall(tag)):
                element.remove(old)
        if tab is not None:
            x+=OFFSETS[tab][0]
            y+=OFFSETS[tab][1]
        for path,value in [('Name','ui_'+name),('X',x),('Y',y),('ShowLabel','false')]:
            put(element,path,value,path=='Name')
        if tab is not None:
            put(element,'VisibleCode',f'activeTab == {tab}',True)
        shapes.append(element)
        return element

    def text(name, x, y, content='', size=15, bold=False, tab=None, expr=None, color=-16777216):
        element = clone(text_template,name,x,y,tab)
        for path,value in [('Text',content),('Font/Name','SansSerif'),('Font/Size',size),
                            ('Font/Style',int(bold)),('Color',color),('Alignment','LEFT')]:
            put(element,path,value,path=='Text')
        if expr is not None:
            put(element,'TextCode',expr,True)
        return element

    def rect(name,x,y,w,h,tab=None,fill=-526345,expr=None,action=None):
        element = clone(rect_template,name,x,y,tab)
        for path,value in [('Width',w),('Height',h),('LineColor',-8355712),('FillColor',fill)]:
            put(element,path,value)
        if expr is not None:
            put(element,'FillColorCode',expr,True)
        if action is not None:
            put(element,'OnClickCode',action,True)
        return element

    def button(name,x,y,w,label,action,tab=None,selected='false'):
        if tab is not None:
            x+=OFFSETS[tab][0]
            y+=OFFSETS[tab][1]
        element=E.SubElement(shapes,'Control',Type='Button')
        for path,value in [('EmbeddedIcon','false'),('Id',uid()),('Name','ui_'+name+'Button'),
                           ('X',x),('Y',y),('Label/X',0),('Label/Y',-10),
                           ('PublicFlag','true'),('PresentationFlag','true'),('ShowLabel','false')]:
            put(element,path,value,path=='Name')
        basic=E.SubElement(element,'BasicProperties',Width=str(w),Height='28')
        for path,value in [('EmbeddedIcon','false'),('TextColor',-16777216),('Enabled','true')]:
            put(basic,path,value)
        put(basic,'ActionCode',action,True)
        if tab is not None:
            put(basic,'VisibleCode',f'activeTab == {tab}',True)
        extended=E.SubElement(element,'ExtendedProperties')
        E.SubElement(extended,'Font',Name='SansSerif',Size='14',Style='1')
        put(extended,'LabelText',label,True)

    shared_names={'heading','author','clock','loadLegend','headerBackground'}
    for original in shapes:
        if original.findtext('Name') in shared_names:
            for previous in list(original.findall('VisibleCode')):
                original.remove(previous)
    for page in OFFSETS:
        if page:
            for original in [x for x in list(shapes) if x.findtext('Name') in shared_names]:
                copy=deepcopy(original)
                for ident in copy.iter('Id'):ident.text=uid()
                put(copy,'Name','ui_shared'+str(page)+'_'+original.findtext('Name'),True)
                put(copy,'X',float(original.findtext('X'))+OFFSETS[page][0])
                put(copy,'Y',float(original.findtext('Y'))+OFFSETS[page][1])
                put(copy,'VisibleCode',f'activeTab == {page}',True)
                shapes.append(copy)
        for slot, (i, label) in enumerate(((0, 'Сравнение'), (1, 'Как работает модель'), (3, 'Время обработки'))):
            button('tab'+str(page)+'_'+str(i),25+slot*365,72,345,label,f'showTab({i});',page,f'activeTab == {i}')

    # Live process: every value comes from the actual calculation snapshots.
    for i,label in enumerate(['Постоянные','Масштабирование','Дросселирование','Совместно']):
        button('policy'+str(i),25+i*265,174,250,label,f'choosePolicy({i});',1,f'selectedPolicy == {i}')
    text('processHeading',25,218,expr='"Текущая политика: " + labels[selectedPolicy]',bold=True,tab=1,size=17)
    rect('source',25,260,170,135,1)
    text('sourceTitle',35,272,'Источник запросов',15,True,1)
    text('sourceData',35,306,expr='"Интенсивность: " + fmt(offeredLambda(),0) + " /с\\nПоступило: " + (long)number(selectedPolicy,"received") + "\\nЗапросы создаёт ядро"',size=13,tab=1)
    text('arrow1',198,309,'→',30,True,1)
    rect('admission',235,260,200,135,1)
    text('admissionTitle',245,272,'Допуск / token bucket',15,True,1)
    text('admissionData',245,306,expr='admissionText()',size=12,tab=1)
    text('arrow2',438,309,'→',30,True,1)
    rect('fifo',475,260,155,135,1)
    text('fifoTitle',485,272,'Очередь FIFO',15,True,1)
    text('fifoData',485,306,expr='"Ожидают: " + (long)number(selectedPolicy,"queue") + " / 200\\nПредел ожидания: 2 с\\nПервым пришёл,\\nпервым обслужен"',size=12,tab=1)
    text('arrow3',633,309,'→',30,True,1)
    text('poolTitle',675,242,'Пул серверов: реальные ID и запросы',14,True,1)
    for slot in range(10):
        x,y=675+(slot%5)*84,265+(slot//5)*78
        rect('server'+str(slot),x,y,80,72,1,expr=f'serverColor({slot})')
        text('serverData'+str(slot),x+4,y+8,expr=f'serverText({slot})',size=10,tab=1)
    text('poolLegend',675,428,'Синий: занят. Зелёный: свободен. Жёлтый: запуск.',11,False,1)
    text('decision',25,464,expr='decisionText()',size=13,tab=1)
    text('outcomes',25,492,expr='outcomesText()',size=13,bold=True,tab=1)
    text('latestRequest',25,520,expr='latestRequestText()',size=12,tab=1)
    text('journalHeading',25,553,'Последние переходы: точные времена событий ядра',14,True,1)
    text('journal',25,580,expr='journalCache[selectedPolicy] == null ? "" : journalCache[selectedPolicy]',size=12,tab=1)
    text('sampleNote',675,729,'Экран обновляется раз в секунду.\nЖурнал хранит точные переходы.\nВыведенные серверы остаются в истории.',11,False,1)

    text('serviceHeading',25,179,'Дополнительный эксперимент: среднее время обработки запроса',18,True,3)
    text('serviceMethod',25,211,'4 уровня среднего m × 4 политики × 15 общих seeds = 240 фактических прогонов. Профиль нагрузки одинаковый.',13,False,3)
    for k,label in enumerate(['m = 0,125 с','m = 0,25 с','m = 0,5 с','m = 1 с']):
        button('mean'+str(k),25+k*265,247,250,label,f'chooseServiceCase({k});',3,f'serviceCase == {k}')
    text('serviceSelected',25,304,expr='"Среднее m=" + fmt(serviceLevels[serviceCase],3) + " с; скорость одного сервера=" + fmt(1/serviceLevels[serviceCase],1) + " запросов/с"',bold=True,tab=3)
    columns=[('Политика',25),('S, %',295),('95% интервал S, %',440),('Средний p95, с',705),('Экземпляр-часы',905)]
    for k,(label,x) in enumerate(columns):text('serviceCol'+str(k),x,354,label,14,True,3)
    for i,label in enumerate(['Постоянные серверы','Автомасштабирование','Дросселирование','Совместный режим']):
        y=402+i*55
        text('servicePolicy'+str(i),25,y,label,15,True,3)
        for column,(_,x) in enumerate(columns[1:]):text('serviceResult'+str(i)+'_'+str(column),x,y,expr=f'resultCell({i},{column})',size=15,tab=3)
    text('serviceFacts',25,652,'Это результаты повторных расчётов, а не показатели одного текущего запуска.\nS считается от всех поступлений. p95 относится только к завершённым запросам.\nПри m=1 с даже без очередей E[S] <= 1-exp(-2) = 86,47%.',14,False,3)
    text('serviceLaunch',25,729,'Новый прогон: стрелка справа от зелёной Run -> Cloud_Load_Coursework / Processing_0125, 0250, 0500 или 1000.\nF5 повторяет последний выбранный эксперимент. Проверьте среднее время в верхней строке.',12,True,3)

    experiments = model.find('Experiments')
    for experiment in list(experiments):
        if experiment.findtext('Name','').startswith('Processing_'):
            experiments.remove(experiment)
    template = next(e for e in experiments if e.findtext('Name') == 'Simulation')
    # H=1800 closes and exports all kernels. The remaining engine lifetime is
    # a lightweight 1 Hz viewer, allowing result tabs to remain interactive.
    put(template,'ModelTimeProperties/FinalTime',86400)
    for mean, suffix in zip(MEANS,['0125','0250','0500','1000']):
        experiment = deepcopy(template)
        for ident in experiment.iter('Id'):ident.text=uid()
        put(experiment,'Name','Processing_'+suffix,True)
        put(experiment,'PresentationProperties/Title','Время обработки m='+str(mean)+' с',True)
        set_experiment_parameter(experiment,'serviceMean',str(mean))
        experiments.append(experiment)
    put(model,'Frame/Width',1120)
    put(model,'Frame/Height',800)
    xml = E.tostring(tree,encoding='UTF-8',xml_declaration=True,pretty_print=True)
    xml = xml.decode('utf-8').replace('\u2013','-').replace('\u2014','-').encode('utf-8')
    assert b'Processing_0125' in xml and b'viewServiceTime' in xml
    identifiers=[x.text for x in model.iter('Id')]
    assert len(identifiers)==len(set(identifiers)), 'Duplicate IDs'
    PATH.write_bytes(xml)
    print(json.dumps({'alp':str(PATH),'agent_classes':[c.findtext('Name') for c in classes],
                      'experiments':[e.findtext('Name') for e in experiments],
                      'shapes':len(shapes),'bytes':len(xml)},ensure_ascii=False,indent=2))


if __name__ == '__main__':upgrade()
