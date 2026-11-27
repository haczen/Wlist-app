/* WList mobile Live2D stage. All assets are bundled; the page has no API credentials. */
(function () {
  'use strict';
  var catalog = {
    shizuku: {file:'live2d/shizuku/shizuku.model.json', h:260, dx:-3, gen:2},
    tororo: {file:'live2d/tororo/tororo.model3.json', h:270, dx:-5, gen:4},
    hijiki: {file:'live2d/hijiki/hijiki.model3.json', h:270, dx:-4, gen:4},
    rice: {file:'live2d/rice/rice_pro_t03.model3.json', h:340, dx:-70, gen:4},
    hiyori: {file:'live2d/hiyori/hiyori_free_t08.model3.json', h:390, dx:-1, gen:4}
  };
  var app, model, key='', speaking=false, epoch=0, timer;
  var fallback=document.getElementById('fallback'), stage=document.getElementById('stage');
  window.WlistPet = {state:'loading', setState:setState};
  function play() {
    if (!model || document.hidden) return;
    var settings=model.internalModel.settings || {};
    var table=(settings.FileReferences && settings.FileReferences.Motions) || settings.motions || {};
    var groups=Object.keys(table).filter(function(g){return table[g].length && g.toLowerCase()!=='idle';});
    if (groups.length) Promise.resolve(model.motion(groups[Math.floor(Math.random()*groups.length)])).catch(function(){});
    try { Promise.resolve(model.expression()).catch(function(){}); } catch(ignored) {}
  }
  function schedule() {
    clearTimeout(timer);
    timer=setTimeout(function(){play();schedule();},18000+Math.random()*22000);
  }
  function setState(next, talking) {
    speaking=!!talking;
    document.body.classList.toggle('speaking',speaking);
    if (next===key) return;
    key=catalog[next] ? next : 'rice';
    load(key);
  }
  async function load(next) {
    var run=++epoch, cat=catalog[next];
    window.WlistPet.state='loading';
    fallback.classList.remove('hidden');
    if (model) {app.stage.removeChild(model);model.destroy();model=null;}
    try {
      if (!window.PIXI || !PIXI.live2d) throw new Error('No renderer');
      PIXI.live2d.config.sound=false;
      PIXI.live2d.Live2DModel.registerTicker(PIXI.Ticker);
      if (!app) {
        app=new PIXI.Application({width:320,height:440,backgroundAlpha:0,antialias:true,resolution:1});
        app.ticker.maxFPS=30;
        try {if(app.renderer.events) app.renderer.events.destroy();} catch(ignored) {}
        stage.appendChild(app.view);
        app.view.addEventListener('webglcontextlost',function(e){e.preventDefault();fallback.classList.remove('hidden');});
        app.view.addEventListener('webglcontextrestored',function(){load(key);});
      }
      var loaded=await PIXI.live2d.Live2DModel.from(cat.file,{autoInteract:false});
      if (run!==epoch) {loaded.destroy();return;}
      model=loaded;
      model.anchor.set(.5,1);
      var scale=cat.h/model.height;
      model.scale.set(scale);
      model.position.set(160+cat.dx,420);
      app.stage.addChild(model);
      model.internalModel.on('beforeModelUpdate',function(){
        if (!speaking) return;
        var mouth=.25+.65*Math.abs(Math.sin(performance.now()/105));
        var core=model.internalModel.coreModel;
        if (cat.gen===4) core.setParameterValueById('ParamMouthOpenY',mouth);
        else core.setParamFloat('PARAM_MOUTH_OPEN_Y',mouth);
      });
      fallback.classList.add('hidden');
      window.WlistPet.state='ready';
      schedule();
    } catch(error) {
      if(run!==epoch) return;
      window.WlistPet.state='fallback';
      fallback.classList.remove('hidden');
    }
  }
  stage.addEventListener('pointerdown',play);
  stage.addEventListener('pointermove',function(e){
    if(!model) return;
    var rect=app.view.getBoundingClientRect();
    try {model.focus((e.clientX-rect.left)/rect.width*320,(e.clientY-rect.top)/rect.height*440);} catch(ignored) {}
  });
  document.addEventListener('visibilitychange',function(){
    if(app) {if(document.hidden) app.stop();else app.start();}
    if(document.hidden) clearTimeout(timer);else schedule();
  });
  setState('rice',false);
})();
