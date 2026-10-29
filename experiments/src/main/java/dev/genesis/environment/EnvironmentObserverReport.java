package dev.genesis.environment;

import dev.genesis.core.environment.EnvironmentSimulation;
import dev.genesis.core.environment.EnvironmentState;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** A bounded, standalone historical map of sampled laboratory states; no network or inferred thoughts. */
final class EnvironmentObserverReport {
    record Frame(long seed, EnvironmentState.Condition condition, long tick,
                 List<EnvironmentState.Region> regions, List<EnvironmentState.Resident> residents) {
        Frame { regions = List.copyOf(regions); residents = List.copyOf(residents); }
        static Frame from(EnvironmentState state) {
            EnvironmentSimulation.restore(state);
            return new Frame(state.seed(), state.condition(), state.tick(), state.regions(), state.residents());
        }
    }

    private EnvironmentObserverReport() { }

    static void write(Path path, List<Frame> frames) throws IOException {
        if (frames.isEmpty() || frames.size() > 1296) throw new IllegalArgumentException("Invalid historical frame count");
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < frames.size(); i++) {
            if (i > 0) json.append(',');
            Frame frame = frames.get(i);
            json.append("{\"seed\":\"").append(frame.seed()).append("\",\"condition\":\"")
                    .append(frame.condition().name()).append("\",\"tick\":").append(frame.tick()).append(",\"regions\":[");
            for (int j = 0; j < frame.regions().size(); j++) {
                if (j > 0) json.append(',');
                var region = frame.regions().get(j);
                json.append('[').append(region.id()).append(',').append(region.water()).append(',').append(region.food()).append(']');
            }
            json.append("],\"residents\":[");
            for (int j = 0; j < frame.residents().size(); j++) {
                if (j > 0) json.append(',');
                var person = frame.residents().get(j);
                json.append('[').append(person.id()).append(',').append(person.regionId()).append(',')
                        .append(person.health()).append(',').append(person.hunger()).append(',').append(person.thirst())
                        .append(',').append(person.inventory().food()).append(',').append(person.inventory().water())
                        .append(",\"").append(person.lastAction().name()).append("\"]");
            }
            json.append("]}");
        }
        json.append(']');
        Files.writeString(path, HTML.replace("__FRAMES__", json), StandardCharsets.UTF_8);
    }

    private static final String HTML = """
            <!doctype html><html lang="ru"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
            <title>Genesis — природа и поселение</title><style>
            :root{color-scheme:dark;font:16px/1.55 system-ui,sans-serif;background:#0c1521;color:#e7eff8}
            *{box-sizing:border-box}body{max-width:1180px;margin:auto;padding:26px}h1{font-size:clamp(25px,4vw,38px);line-height:1.2;margin:10px 0}
            h2{font-size:20px}p{color:#bacbdf}a{color:#83d4ff}.eyebrow{color:#7bdec1;letter-spacing:.12em;font-size:12px}
            .panel{background:#152334;border:1px solid #2d4055;border-radius:14px;padding:20px;margin:18px 0}
            .controls{display:flex;gap:14px;align-items:center;flex-wrap:wrap}select,button{font:inherit;color:inherit;background:#24394f;border:1px solid #54718c;border-radius:7px;padding:8px}
            button{cursor:pointer}input{accent-color:#73d5bf;min-width:160px;flex:1}label{display:flex;align-items:center;gap:10px}
            .columns{display:grid;grid-template-columns:1fr 1fr;gap:20px}.map{display:grid;grid-template-columns:1fr 1fr;gap:12px}
            .region{border:1px solid #476079;border-radius:12px;padding:16px;min-height:150px}.region h3{margin:0 0 10px}
            .pill{display:inline-block;background:#0b1725;border-radius:5px;padding:2px 7px;margin:3px 3px 0 0;font-size:13px}
            .water{color:#8cd9ff}.food{color:#9fe6ab}.muted{font-size:13px;color:#a8bbd0}svg{display:block;width:100%;height:150px}
            .table-wrap{overflow:auto}table{width:100%;border-collapse:collapse;text-align:left}th,td{padding:9px;border-bottom:1px solid #2d4055;white-space:nowrap}th{color:#9eb6cd;font-size:13px}
            .note{border-left:3px solid #d2b778;padding-left:14px}output{min-width:100px}
            @media(max-width:780px){body{padding:16px}.columns{grid-template-columns:1fr}.panel{padding:14px}}
            </style></head><body>
            <div class="eyebrow">GENESIS / РЕГИОНАЛЬНЫЙ ЭКСПЕРИМЕНТ</div>
            <h1>Как вода меняет жизнь поселения</h1>
            <p>Четыре региона, десять жителей и две версии осадков при одинаковом seed.
            Карта показывает объективное состояние среды, доступное наблюдателю.</p>
            <div class="panel controls"><label>Сценарий <select id="scenario" aria-label="Сценарий"></select></label>
            <button id="play" type="button">Воспроизвести</button><label for="time">Время</label>
            <input id="time" type="range" min="0" value="0" aria-label="Сохранённый шаг"><output id="step"></output></div>
            <div class="columns"><section class="panel"><h2>Историческая карта</h2><div id="map" class="map"></div>
            <p class="muted">Соседство — общая сторона. Вода и пища показаны в условных единицах; значки — живые жители.</p></section>
            <section class="panel"><h2>Запасы в регионах</h2><svg id="chart" viewBox="0 0 400 150" role="img" aria-label="Изменение региональных запасов"></svg>
            <p><span class="water">● Вода: доля от 640</span> · <span class="food">● Пища: доля от 480</span></p>
            <p id="totals"></p><p class="muted">Кривые показывают всю записанную траекторию. Личные запасы не входят в кривые.</p></section></div>
            <section class="panel"><h2>Жители на выбранном шаге</h2><div class="table-wrap"><table><thead><tr>
            <th>Житель</th><th>Регион</th><th>Здоровье</th><th>Голод</th><th>Жажда</th><th>Еда / вода</th><th>Последнее действие</th>
            </tr></thead><tbody id="people"></tbody></table></div></section>
            <p class="note">Это агрегированная игровая модель: осадки → водный запас → рост пищи → нужды → локальное перемещение.
            Шаги не равны дням или годам. Диагнозы, эпидемии, политика и природные катастрофы здесь не моделируются.
            Социальная память из другого эксперимента пока не подключена. Кадры выборочные, не каждый шаг.</p>
            <p class="muted">Источник данных: <a href="history.csv">history.csv</a> · <a href="metrics.csv">metrics.csv</a> ·
            <a href="manifest.properties">параметры</a>. Этот файл работает локально, без сервера и сети.</p>
            <script id="frames" type="application/json">__FRAMES__</script><script>
            'use strict';
            const frames=JSON.parse(document.getElementById('frames').textContent);
            const select=document.getElementById('scenario'), time=document.getElementById('time'), play=document.getElementById('play');
            const groups=new Map();let timer=null;
            for(const f of frames){const key=f.seed+' / '+f.condition;if(!groups.has(key))groups.set(key,[]);groups.get(key).push(f);}
            for(const [key,list] of groups){const option=document.createElement('option');option.value=key;
              option.textContent='Seed '+list[0].seed+' — '+(list[0].condition==='NORMAL'?'обычные осадки':'сниженные осадки');select.append(option);}
            const actions={REST:'Отдых',GATHER_WATER:'Сбор воды',GATHER_FOOD:'Сбор пищи',DRINK:'Питьё',EAT:'Еда',MOVE:'Переход',DEAD:'Умер'};
            const pct=x=>Math.round(x*100)+'%';
            function stop(){if(timer!==null)clearInterval(timer);timer=null;play.textContent='Воспроизвести';}
            function add(parent,tag,text,cls){const node=document.createElement(tag);node.textContent=text;if(cls)node.className=cls;parent.append(node);return node;}
            function draw(){const list=groups.get(select.value);time.max=list.length-1;const f=list[Number(time.value)];
              document.getElementById('step').textContent='Шаг '+f.tick;
              const map=document.getElementById('map');map.replaceChildren();
              for(const r of f.regions){const cell=add(map,'div','','region');cell.style.background='rgba(41,133,173,'+(0.08+0.3*r[1]/160)+')';
                add(cell,'h3','Регион '+r[0]);add(cell,'div','Вода: '+r[1],'water');add(cell,'div','Пища: '+r[2],'food');
                for(const p of f.residents.filter(p=>p[1]===r[0]&&p[2]>0))add(cell,'span','#'+p[0]+' · '+pct(p[2]),'pill');}
              const people=document.getElementById('people');people.replaceChildren();
              for(const p of f.residents){const row=document.createElement('tr');people.append(row);
                for(const value of ['#'+p[0],p[1],pct(p[2]),pct(p[3]),pct(p[4]),p[5]+' / '+p[6],actions[p[7]]||p[7]])add(row,'td',String(value));}
              const alive=f.residents.filter(p=>p[2]>0).length;
              document.getElementById('totals').textContent='Живы: '+alive+'/10. Среднее здоровье всех жителей: '+pct(f.residents.reduce((s,p)=>s+p[2],0)/f.residents.length)+'.';
              const svg=document.getElementById('chart');svg.replaceChildren();
              for(const [field,cap,color] of [[1,640,'#8cd9ff'],[2,480,'#9fe6ab']]){
                const line=document.createElementNS('http://www.w3.org/2000/svg','polyline');
                line.setAttribute('points',list.map((v,i)=>(i/Math.max(1,list.length-1)*380+10)+','+(140-v.regions.reduce((s,r)=>s+r[field],0)/cap*130)).join(' '));
                line.setAttribute('fill','none');line.setAttribute('stroke',color);line.setAttribute('stroke-width','3');svg.append(line);}
              const marker=document.createElementNS('http://www.w3.org/2000/svg','line');const x=Number(time.value)/Math.max(1,list.length-1)*380+10;
              for(const [k,v] of Object.entries({x1:x,x2:x,y1:5,y2:145,stroke:'#e7eff8','stroke-dasharray':'4 4'}))marker.setAttribute(k,String(v));svg.append(marker);}
            select.addEventListener('change',()=>{stop();time.value=0;draw();});time.addEventListener('input',()=>{stop();draw();});
            play.addEventListener('click',()=>{if(timer!==null){stop();return;}if(Number(time.value)>=Number(time.max))time.value=0;
              play.textContent='Пауза';draw();timer=setInterval(()=>{if(Number(time.value)>=Number(time.max)){stop();return;}time.value=Number(time.value)+1;draw();},200);});
            draw();
            </script></body></html>
            """;
}
