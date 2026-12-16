import {useEffect,useRef} from 'react';
import {EditorState,Compartment} from '@codemirror/state';
import {EditorView,lineNumbers,highlightActiveLine,keymap} from '@codemirror/view';
import {defaultKeymap,history,historyKeymap,indentWithTab} from '@codemirror/commands';
import {syntaxHighlighting,defaultHighlightStyle,indentOnInput} from '@codemirror/language';
import {python} from '@codemirror/lang-python';
import {markdown} from '@codemirror/lang-markdown';
import {json} from '@codemirror/lang-json';
export function CodeEditor({value,path,readOnly=false,line,onChange,onSave}:{value:string;path:string;readOnly?:boolean;line?:{number:number;column?:number;token:number};onChange:(value:string)=>void;onSave?:()=>void}){
 const root=useRef<HTMLDivElement>(null),editor=useRef<EditorView|null>(null),callbacks=useRef({onChange,onSave});callbacks.current={onChange,onSave};const access=useRef(new Compartment()),external=useRef(false);
 useEffect(()=>{if(!root.current)return;const language=path.endsWith('.py')?python():path.endsWith('.md')?markdown():path.endsWith('.json')?json():[];const view=new EditorView({parent:root.current,state:EditorState.create({doc:value,extensions:[lineNumbers(),highlightActiveLine(),history(),indentOnInput(),syntaxHighlighting(defaultHighlightStyle),language,keymap.of([{key:'Mod-s',run:()=>{callbacks.current.onSave?.();return true;}},...defaultKeymap,...historyKeymap,indentWithTab]),access.current.of([EditorState.readOnly.of(readOnly),EditorView.editable.of(!readOnly)]),EditorView.contentAttributes.of({'aria-label':`编辑 ${path}`}),EditorView.updateListener.of(update=>{if(update.docChanged&&!external.current)callbacks.current.onChange(update.state.doc.toString());})]})});editor.current=view;return()=>{editor.current=null;view.destroy();};},[path]);
 useEffect(()=>{const view=editor.current;if(view&&view.state.doc.toString()!==value){external.current=true;try{view.dispatch({changes:{from:0,to:view.state.doc.length,insert:value}});}finally{external.current=false;}}},[value]);
 useEffect(()=>{editor.current?.dispatch({effects:access.current.reconfigure([EditorState.readOnly.of(readOnly),EditorView.editable.of(!readOnly)])});},[readOnly]);
 useEffect(()=>{const view=editor.current;if(!view||!line)return;const target=view.state.doc.line(Math.max(1,Math.min(line.number,view.state.doc.lines)));const anchor=target.from+Math.max(0,Math.min(target.length,(line.column??1)-1));view.dispatch({selection:{anchor},effects:EditorView.scrollIntoView(anchor,{y:'center'})});view.focus();},[line,path]);
 return <div className="rw-code" ref={root}/>;
}
