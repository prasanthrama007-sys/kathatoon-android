# Copies the studio page into the Android app and swaps the Google Fonts link for the
# bundled fonts, so the app works offline and makes no font requests.
import sys,re
src,dst=sys.argv[1],sys.argv[2]
s=open(src,encoding='utf-8').read()
s=re.sub(r'<link rel="preconnect" href="https://fonts.googleapis.com">\s*','',s)
s=re.sub(r'<link href="https://fonts.googleapis.com/css2[^"]*" rel="stylesheet">','<link href="fonts.css" rel="stylesheet">',s)
assert 'fonts.googleapis' not in s
open(dst,'w',encoding='utf-8').write(s)
