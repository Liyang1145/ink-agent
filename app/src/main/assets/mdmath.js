// Markdown + KaTeX renderer shared by raster.html and library.html (agent.html keeps its own copy).
var md = window.markdownit({html:false, linkify:true, breaks:true});
function esc(s){return String(s).replace(/[&<>"]/g,function(c){return {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c];});}
function tex(src, display){
  src=String(src).replace(/\u00b7/g,'\\cdot ');
  // book typesetting: inline math stays text-style (a \dfrac / \displaystyle in a sentence blows up its line height)
  if (!display && window.INLINE_TEXTSTYLE) src=src.replace(/\\displaystyle\s*/g,'').replace(/\\dfrac/g,'\\frac').replace(/\\dbinom/g,'\\binom');
  // one text size for everything on the page: KaTeX size switches (\large, \small…) would make a block jump in size
  if (window.NOTE_UNIFORM) src=src.replace(/\\(tiny|scriptsize|footnotesize|small|normalsize|large|Large|LARGE|huge|Huge)(?![A-Za-z])\s*/g,'');
  try { return katex.renderToString(src,{displayMode:display,throwOnError:true}); }
  catch(e){
    try { return katex.renderToString(src,{displayMode:display,strict:'ignore',throwOnError:false}); }
    catch(e2){ return '<span class="math-err">'+esc(src)+'</span>'; }
  }
}
function renderWithMath(src){
  var maths=[], out='';
  function inlineMath(t){
    return t.replace(/\$\$([\s\S]+?)\$\$|\$(?!\s)([^$\n]+?)\$/g,function(m,a,b){
      maths.push(tex((a!==undefined?a:b).trim(),a!==undefined)); var tk='MATHTOKEN'+(maths.length-1)+'X';
      return a!==undefined?'\n\n'+tk+'\n\n':tk; });
  }
  var parts=src.split(/(```[\s\S]*?(?:```|$)|`[^`\n]*`)/);
  for (var p=0;p<parts.length;p++){
    var s=parts[p];
    if (p%2===1){ out+=s; continue; }
    s=s.replace(/\$\$([\s\S]+?)\$\$|\\\[([\s\S]+?)\\\]|\\\(([\s\S]+?)\\\)|\$(?!\s)([^$\n]+?)\$(?!\d)/g,function(m,a,b,c,d){
      var display=(a!==undefined||b!==undefined);
      var body=a!==undefined?a:b!==undefined?b:c!==undefined?c:d;
      if (d!==undefined && /\s$/.test(d)) return m;
      // Chinese prose inside a display formula (\text{第二步：…}) can't wrap in KaTeX and comes out as a long
      // bold/odd line: typeset it as a normal paragraph with inline math instead (window.NOTE_PROSE, raster only)
      if (display && window.NOTE_PROSE) { var pr=texProse(body,6); if (pr!==null) return '\n\n'+inlineMath(pr)+'\n\n'; }
      maths.push(tex(body.trim(),display));
      var token='MATHTOKEN'+(maths.length-1)+'X';
      return display?'\n\n'+token+'\n\n':token;
    });
    if (window.NOTE_PROSE) s=s.replace(/\*\*(?=\S)([^*\n]*?\S)\*\*/g,'BOLDOPENX$1BOLDCLOSEX');
    out+=s;
  }
  var html=md.render(out);
  if (window.NOTE_PROSE) html=html.replace(/BOLDOPENX/g,'<strong>').replace(/BOLDCLOSEX/g,'</strong>');
  html=html.replace(/<p>MATHTOKEN(\d+)X<\/p>/g,function(m,n){return maths[+n];});
  return html.replace(/MATHTOKEN(\d+)X/g,function(m,n){return maths[+n];});
}

// Text-mode commands whose argument is prose; \textbf/\mathbf become **bold** in the paragraph.
var PROSE_CMD=/^\\(text|textrm|textnormal|textsf|textit|textbf|mbox|hbox|mathrm|mathbf|mathsf|mathit)\s*\{/;
var CJK=/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/;
/** LaTeX line(s) with Chinese prose → markdown paragraph(s) with $inline$ math, or null when there is no prose.
 *  Lines are split at \\ (and blank lines); a line without Chinese stays a $$display$$ formula.
 *  Same rules as CanvasTools.latexToNote (Kotlin) and agentlab/l2n.py. */
function texProse(src, minCjk){
  src=String(src);
  if(!CJK.test(src)||/\\begin\{/.test(src)) return null;
  if(minCjk&&(src.match(/[\u4e00-\u9fff]/g)||[]).length<minCjk) return null;  // a short \text{（偶函数）} label stays in the formula
  var lines=src.split(/\n\s*\n|\\\\(?:\[[^\]]*\])?/).map(function(l){return l.trim();}).filter(function(l){return l;});
  return lines.map(function(line){
    if(!CJK.test(line)) return '$$'+line+'$$';
    var out='', math='', i=0;
    function flush(){ var m=math.replace(/^(\\[ ,;:!]|\\q?quad|~|\s)+|(\\[ ,;:!]|\\q?quad|~|\s)+$/g,''); if(m) out+='$'+m+'$'; math=''; }
    while(i<line.length){
      var rest=line.slice(i), cm=PROSE_CMD.exec(rest);
      if(cm){
        var d=1, j=cm[0].length;
        while(j<rest.length&&d>0){ if(rest[j]==='{') d++; else if(rest[j]==='}') d--; if(d>0) j++; }
        var inner=rest.slice(cm[0].length,j), bold=/bf$/.test(cm[1]);
        if(CJK.test(inner)||!inner.trim()){
          flush(); var t=inner.replace(/\\quad/g,'\u3000').replace(/\\ /g,' ').replace(/\\,/g,' ');
          out+=bold&&t.trim()?t.match(/^\s*/)[0]+'**'+t.trim()+'**'+t.match(/\s*$/)[0]:t;
        } else math+=rest.slice(0,j+1);
        i+=j+1;
      } else if(/^\\q?quad(?![A-Za-z])/.test(rest)){
        var q=/^\\qquad/.test(rest);
        if(math.trim()) math+=q?'\\qquad':'\\quad'; else out+='\u3000';
        i+=q?6:5;
      } else if(CJK.test(line[i])){ flush(); out+=line[i]; i++; }
      else { math+=line[i]; i++; }
    }
    flush();
    return proseTidy(out);
  }).join('\n\n');
}
// shared tidy-up: one bold run across inline math between bold pieces, a space between a Chinese character and math
function proseTidy(out){
  return out.replace(/ {2,}/g,' ').replace(/\*\*\*\*/g,'').replace(/\*\*(\s*(?:\$[^$]+\$\s*)+)\*\*/g,'$1')
    .replace(/([\u4e00-\u9fff])\$(?=[^$\s][^$]*\$)/g,'$1 $').replace(/(\$[^$\s][^$]*\$)(?=[\u4e00-\u9fff])/g,'$1 ').replace(/ {2,}/g,' ').trim();
}
