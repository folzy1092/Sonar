"""Общий тестовый список и ответы команд для N04 и N08."""
def populate(page):
    run=page.evaluate
    run("""() => {
          studio.setup()
          layers.account.checked=true
          fixture.settings.verifiedProfileStamp=()=> 'fixture'
          const api=fixture.api
          const tracks=fixture.player.tracks.slice(0,4).map((tr,i)=>({...tr,ref:'sc:'+([1,1,2,3][i]),
            title:['Берег','Берег','Ночь','Поля'][i], artist:'Север',item_id:'key-'+i,available:true}))
          const list={id:'pl_set',name:'Дорога',tracks,track_count:tracks.length,hidden:false,
            duration_ms:600000,owner:null,collaborators:[],covers:[]}
          api.playlist=async()=>JSON.parse(JSON.stringify(list))
          api.playlists=async()=>[{...list,tracks:null}]
          window.log=[]
          window.moods={'sc:1':['run'],'sc:3':['night']}
          window.pinned={}
          window.fail=true
          api.trackMoods=async ref=>moods[ref]??[]
          api.setTrackMoods=async(ref,values)=>{
            log.push(['tag',ref,...values])
            if(ref==='sc:2' && fail) {fail=false;throw Error('fixture')}
            return moods[ref]=values
          }
          api.trackSources=async ref=>({services:ref==='sc:3'?['sc']:['sc','ym'],pinned:pinned[ref]??null})
          api.setTrackSource=async(ref,id)=>{log.push(['pin',ref,id]);pinned[ref]=id}
          fixture.player.sourceChanged=async()=>{}
          window.saved=new Set(['sc:3'])
          api.trackAudioStorage=async ref=>saved.has(ref)?'downloaded':'online'
          api.downloadTracks=async rows=>{for(const tr of rows){saved.add(tr.ref);log.push(['save',tr.ref])};return rows.length}
          api.downloadsRemove=async refs=>{for(const ref of refs){saved.delete(ref);log.push(['drop',ref])}}
          api.diskFree=async()=>100000000000
          studio.router.go('playlist',list.id)
        }""")
