import {useEffect,useLayoutEffect,useRef} from 'react';
import {EditorState,Compartment} from '@codemirror/state';
import {EditorView,lineNumbers,highlightActiveLine,keymap} from '@codemirror/view';
import {defaultKeymap,history,historyKeymap,indentWithTab} from '@codemirror/commands';
import {syntaxHighlighting,defaultHighlightStyle,indentOnInput} from '@codemirror/language';
import {python} from '@codemirror/lang-python';
import {markdown} from '@codemirror/lang-markdown';
import {json} from '@codemirror/lang-json';
type CodeEditorProps = {
 value: string;
 path: string;
 readOnly?: boolean;
 resetHistoryOnReplace?: boolean;
 onChange: (value:string)=>void;
 onSave?: ()=>void;
};

export function CodeEditor({value,path,readOnly=false,resetHistoryOnReplace=false,onChange,onSave}:CodeEditorProps){
 const root=useRef<HTMLDivElement>(null);
 const editor=useRef<EditorView|null>(null);
 const callbacks=useRef({onChange,onSave});
 callbacks.current={onChange,onSave};
 const access=useRef(new Compartment());
 const external=useRef(false);
 const permissions=()=>[EditorState.readOnly.of(readOnly),EditorView.editable.of(!readOnly)];
 const createState=()=>{
  const language=path.endsWith('.py')?python():path.endsWith('.md')?markdown():path.endsWith('.json')?json():[];
  return EditorState.create({doc:value,extensions:[
   lineNumbers(),highlightActiveLine(),history(),indentOnInput(),syntaxHighlighting(defaultHighlightStyle),language,
   keymap.of([{key:'Mod-s',run:()=>{callbacks.current.onSave?.();return true;}},...defaultKeymap,...historyKeymap,indentWithTab]),
   access.current.of(permissions()),
   EditorView.contentAttributes.of({'aria-label':`编辑 ${path}`}),
   EditorView.updateListener.of(update=>{
    if(update.docChanged&&!external.current)callbacks.current.onChange(update.state.doc.toString());
   }),
  ]});
 };
 useLayoutEffect(()=>{
  if(!root.current)return;
  const view=new EditorView({parent:root.current,state:createState()});
  editor.current=view;
  return()=>{editor.current=null;view.destroy();};
 },[path]);
 useLayoutEffect(()=>{
  const view=editor.current;
  if(!view||view.state.doc.toString()===value)return;
  if(resetHistoryOnReplace){
   // Replacing a Skill snapshot must not make discarded edits available to Undo.
   const {scrollTop,scrollLeft}=view.scrollDOM;
   view.setState(createState());
   view.scrollDOM.scrollTop=scrollTop;
   view.scrollDOM.scrollLeft=scrollLeft;
   return;
  }
  external.current=true;
  try{view.dispatch({changes:{from:0,to:view.state.doc.length,insert:value}});}
  finally{external.current=false;}
 },[value,resetHistoryOnReplace]);
 useEffect(()=>{
  editor.current?.dispatch({effects:access.current.reconfigure(permissions())});
 },[readOnly]);
 return <div className="rw-code" ref={root}/>;
}
