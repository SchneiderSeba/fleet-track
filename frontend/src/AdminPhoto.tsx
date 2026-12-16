import { useEffect, useState } from "react";
import { Icon, type IconName } from "./Icon";

export function AdminPhoto({path,token,revision,icon}:{path:string;token:string;revision?:string;icon:IconName}) {
  const [photo,setPhoto] = useState<{key:string;url:string}>();
  const key = path + ":" + revision;
  useEffect(() => {
    if (!revision) return;
    let url: string | undefined;
    const abort = new AbortController();
    fetch("/api" + path, {headers:{Authorization:`Bearer ${token}`},cache:"no-store",signal:abort.signal})
      .then(response => response.ok ? response.blob() : undefined)
      .then(blob => {
        if (blob && !abort.signal.aborted) {
          url = URL.createObjectURL(blob);
          setPhoto({key,url});
        }
      }).catch(() => undefined);
    return () => { abort.abort(); if (url) URL.revokeObjectURL(url); };
  },[key,path,revision,token]);
  return <div className="admin-card-media">
    {revision && photo?.key === key ? <img src={photo.url} alt="" /> : <Icon name={icon} />}
  </div>;
}
