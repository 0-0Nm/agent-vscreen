package com.kilon.agentvscreen.api

/** Only fixed verbs; arguments are JSON data, never interpolated as JS source. */
internal object RenderDom {
    val verbs=setOf("tree","inspect","tap","swipe","input","wait","console","patch","undo")
    fun valid(a:List<String>):Boolean {
        fun sel() = a.getOrNull(1)?.let { it.isNotBlank() && it.length<=256 } == true
        fun coords() = a.drop(1).all { (it.toIntOrNull() ?: -1) in 0..4096 }
        return when(a.firstOrNull()) {
            "undo" -> a.size==1
            "patch" -> a.size==4 && sel() && a[2] in setOf("border-radius","padding","margin","gap","font-size","line-height","letter-spacing","font-weight","width","height","max-width","min-height","color","background-color","opacity","border-color") && a[3].length in 1..80 && a[3].matches(Regex("[a-zA-Z0-9 .%#,+()-]+")) && !a[3].contains("url",true)
            "tree" -> a.size==1 || a.size==2 && (a[1].toIntOrNull() ?: -1) in 1..100
            "inspect" -> a.size==2 && sel()
            "tap" -> (a.size==2 && sel()) || (a.size==3 && coords())
            "swipe" -> a.size==5 && coords()
            "input" -> a.size==3 && sel() && a[2].length<=1000
            "wait" -> a.size in 2..3 && sel() && (a.size==2 || (a[2].toIntOrNull() ?: -1) in 50..5000)
            "console" -> a.size==1
            else -> false
        }
    }
    const val JS = """(a=>{
      'use strict';
      const [op,q,value]=a, W=innerWidth,H=innerHeight;
      const fail=error=>({ok:false,error});
      const rect=e=>{const b=e.getBoundingClientRect();return [b.x,b.y,b.width,b.height].map(Math.round)};
      const visible=e=>{const b=e.getBoundingClientRect(),s=getComputedStyle(e);return b.width>0&&b.height>0&&s.visibility==='visible'&&s.opacity!=='0'&&b.left<W&&b.top<H&&b.right>0&&b.bottom>0};
      const info=e=>({tag:e.localName,id:e.id.slice(0,80),role:e.getAttribute('role')?.slice(0,48),label:(e.getAttribute('aria-label')||e.getAttribute('placeholder')||(!e.matches('input,textarea,select')&&e.innerText)||'').trim().slice(0,80),rect:rect(e),visible:visible(e),disabled:e.matches(':disabled,[aria-disabled=true]')});
      const ok=data=>({ok:true,viewport:[W,H],scroll:[scrollX,scrollY],overflowX:Math.max(0,document.documentElement.scrollWidth-W),...data});
      try {
        if(op==='tree'){
          const nodes=[],limit=Number(q||40),walker=document.createTreeWalker(document.body,NodeFilter.SHOW_ELEMENT);
          let n,seen=0;while((n=walker.nextNode())&&seen++<2500){if(!(n instanceof HTMLElement)||!n.matches('button,input,textarea,select,a,summary,h1,h2,h3,label,[role],[tabindex],[id],[onclick]')||!n.getClientRects().length)continue;
            if(nodes.length===limit)return ok({nodes,truncated:true});nodes.push(info(n))}
          return ok({nodes,truncated:seen>=2500});
        }
        if(op==='undo'){
          const history=window.__atvsxEdits;if(!Array.isArray(history)||!history.length)return fail('NO_EDITS');
          const h=history[history.length-1];if(!h.el.isConnected||h.el.getAttribute('style')!==h.after)return fail('EDIT_CONFLICT');
          if(h.before===null)h.el.removeAttribute('style');else h.el.setAttribute('style',h.before);history.pop();
          return ok({kind:'undo',node:info(h.el),depth:history.length});
        }
        const byPoint=op==='swipe'||(op==='tap'&&a.length===3);
        let x=Number(q),y=Number(value),el;
        if(byPoint){if(x>=W||y>=H)return fail('OUT_OF_VIEW');el=document.elementFromPoint(x,y)}
        else {const matches=document.querySelectorAll(q);if(matches.length>1)return fail('AMBIGUOUS');el=matches[0]}
        if(!el)return fail('NOT_FOUND');
        if(op==='patch'){
          if(!(el instanceof HTMLElement)||!CSS.supports(value,a[3]))return fail('INVALID_STYLE');
          const history=window.__atvsxEdits||(window.__atvsxEdits=[]);
          if(!Array.isArray(history)||history.length>=32)return fail('EDIT_LIMIT');
          const before=el.getAttribute('style'),prev=getComputedStyle(el).getPropertyValue(value);
          el.style.setProperty(value,a[3],'important');const after=el.getAttribute('style');
          if(after===before)return fail('UNCHANGED');history.push({el,before,after});
          return ok({kind:'patch',property:value,previous:prev,computed:getComputedStyle(el).getPropertyValue(value),node:info(el),depth:history.length});
        }
        if(op==='inspect'){
          const s=getComputedStyle(el);return ok({node:info(el),style:{color:s.color,background:s.backgroundColor,font:s.fontSize,padding:s.padding,radius:s.borderRadius,display:s.display,opacity:s.opacity}})
        }
        if(op==='swipe'){
          const x2=Number(a[3]),y2=Number(a[4]);if(x2>=W||y2>=H)return fail('OUT_OF_VIEW');
          let p=el;while(p&&p!==document.body){const s=getComputedStyle(p);if((Math.abs(y-y2)>=Math.abs(x-x2)?p.scrollHeight>p.clientHeight&&/auto|scroll/.test(s.overflowY):p.scrollWidth>p.clientWidth&&/auto|scroll/.test(s.overflowX)))break;p=p.parentElement}
          const target=(!p||p===document.body)?document.scrollingElement:p;
          const before=[target.scrollLeft,target.scrollTop];target.scrollBy({left:x-x2,top:y-y2,behavior:'instant'});const after=[target.scrollLeft,target.scrollTop];return ok({kind:'scroll',before,after,moved:before.some((v,i)=>v!==after[i])});
        }
        if(!visible(el))return fail('NOT_VISIBLE');if(op==='wait')return ok({node:info(el)});
        if(!byPoint){let b=el.getBoundingClientRect();x=(Math.max(b.left,0)+Math.min(W,b.right))/2;y=(Math.max(b.top,0)+Math.min(H,b.bottom))/2;if(!el.contains(document.elementFromPoint(x,y)))return fail('OBSCURED')}
        if(el.closest(':disabled,[inert],[aria-disabled=true]'))return fail('DISABLED');
        if(op==='input'){
          if(!(el instanceof HTMLTextAreaElement||el instanceof HTMLInputElement&&['text','search'].includes(el.type))||el.readOnly||/password|one-time-code|cc-/.test(el.autocomplete))return fail('NOT_PLAIN_TEXT');
          if(el.maxLength>=0&&value.length>el.maxLength)return fail('TOO_LONG');
          const proto=el instanceof HTMLTextAreaElement?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;
          Object.getOwnPropertyDescriptor(proto,'value').set.call(el,value);for(const type of ['input','change'])el.dispatchEvent(new Event(type,{bubbles:true}));return ok({kind:'replace',matched:el.value===value});
        }
        if(op!=='tap')return fail('BAD_OP');
        if(el.closest('a[href],input[type=file],input[type=password],label[for]')||typeof el.click!=='function')return fail('UNSUPPORTED_TARGET');
        el.click();return ok({kind:'dom_click',dispatched:true});
      } catch(e){return fail(e.name==='SyntaxError'?'INVALID_SELECTOR':'DOM_ERROR')}
    })"""
}
