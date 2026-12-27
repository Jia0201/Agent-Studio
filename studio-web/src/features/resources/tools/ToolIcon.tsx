import {Braces, Coffee, Globe, Hexagon} from 'lucide-react';
import type {Kind} from './toolsApi';
const icons = {http:Globe,java:Coffee,python:Braces,node:Hexagon};
export function ToolIcon({kind}:{kind:Kind}) {
  const Icon = icons[kind];
  return <span className="tt-icon" data-kind={kind}><Icon aria-hidden="true"/></span>;
}
