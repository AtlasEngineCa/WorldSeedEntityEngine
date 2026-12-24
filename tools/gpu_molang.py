"""Fail-closed GLSL compiler for bounded, deterministic MoLang rotation modifiers."""
import math,re

DEFAULT={
 'queries':[{'name':'head_yaw','min':-60.,'max':60.,'default':0.},
            {'name':'head_pitch','min':-35.,'max':35.,'default':0.},
            {'name':'attack_sway','min':-1.,'max':1.,'default':0.}],
 'rotations':{'h_head':['query.head_pitch','query.head_yaw',0],
              'left_claw':[0,0,'query.attack_sway * 20 * math.sin(query.anim_time * 360)'],
              'right_claw':[0,0,'-query.attack_sway * 20 * math.sin(query.anim_time * 360)']}
}


def expression(source,queries):
    """Compile the runtime's deterministic expression grammar; unknown inputs fail closed."""
    if isinstance(source,(int,float)):
        if not math.isfinite(source):raise ValueError('Nonfinite GPU MoLang literal')
        return repr(float(source))
    tokens=re.findall(r'(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)|[a-z_][a-z_0-9.]*|&&|\|\||<=|>=|==|!=|[^\s]',source.lower())
    cursor=0
    def peek():return tokens[cursor] if cursor<len(tokens) else ''
    def take(value=None):
        nonlocal cursor
        token=peek()
        if not token or value is not None and token!=value:raise ValueError('Malformed GPU MoLang expression')
        cursor+=1;return token
    def numeric_bool(condition):return '(('+condition+')?1.0:0.0)'
    def primary():
        token=take()
        if token=='(':
            value=ternary();take(')');return value
        if token in ('-','+','!'):
            value=primary();return numeric_bool(value+'==0.0') if token=='!' else token+'('+value+')'
        if token[0].isdigit() or token[0]=='.':return expression(float(token),queries)
        if peek()=='(':
            take('(');args=[]
            if peek()!=')':
                args.append(ternary())
                while peek()==',':take(',');args.append(ternary())
            take(')');name=token.removeprefix('math.')
            unary={'sin','cos','tan','asin','acos','atan','abs','sqrt','exp','ln','floor','ceil','round','trunc','sign'}
            binary={'atan2','pow','mod','min','max'}
            count=1 if name in unary else 2 if name in binary else 3 if name in ('clamp','lerp') else -1
            if not token.startswith('math.') or len(args)!=count:raise ValueError('Unsupported GPU MoLang function: '+token)
            if name in ('sin','cos','tan'):return name+'(radians('+args[0]+'))'
            if name=='asin':return 'degrees(atan('+args[0]+',sqrt(1.0-('+args[0]+')*('+args[0]+'))))'
            if name=='acos':return 'degrees(atan(sqrt(1.0-('+args[0]+')*('+args[0]+')),'+args[0]+'))'
            if name=='atan':return 'degrees(atan('+args[0]+'))'
            if name=='atan2':return '('+args[0]+'==0.0 && '+args[1]+'==0.0?0.0:degrees(atan('+','.join(args)+')))'
            if name=='pow':
                a,b=args
                return '('+a+'<0.0 && '+b+'==trunc('+b+')?pow(abs('+a+'),'+b+')*(mod(abs('+b+'),2.0)==0.0?1.0:-1.0):pow('+a+','+b+'))'
            if name=='ln':name='log'
            if name=='round':return 'floor('+args[0]+'+0.5)'
            if name=='mod':return '('+args[1]+'==0.0?0.0:('+args[0]+'-'+args[1]+'*trunc('+args[0]+'/'+args[1]+')))'
            if name=='lerp':return '('+args[0]+'+('+args[1]+'-'+args[0]+')*'+args[2]+')'
            if name=='clamp':return 'max('+args[1]+',min('+args[2]+','+args[0]+'))'
            return name+'('+','.join(args)+')'
        if token in ('true','false'):return '1.0' if token=='true' else '0.0'
        if token=='math.pi':return repr(math.pi)
        if token.startswith(('q.','query.')):
            name=token.split('.',1)[1]
            if name in ('anim_time','time','life_time'):return 'animTime' # Matches MQLPoint's current life_time approximation.
            if name=='delta_time':return '0.05'
            if name in queries:return f'queries[{queries.index(name)}]'
        raise ValueError('Unbound GPU MoLang input: '+token)
    def binary(operand,ops):
        value=operand()
        while peek() in ops and peek():
            op=take();right=operand()
            if op=='/':value='('+right+'==0.0?0.0:('+value+'/'+right+'))'
            elif op in ('&&','||'):value=numeric_bool('('+value+'!=0.0)'+op+'('+right+'!=0.0)')
            elif op in ('<','>','<=','>=','==','!='):value=numeric_bool(value+op+right)
            else:value='('+value+op+right+')'
        return value
    def multiply():return binary(primary,('*','/'))
    def add():return binary(multiply,('+','-'))
    def compare():return binary(add,('<','>','<=','>=','==','!='))
    def conjunction():return binary(compare,('&&',))
    def disjunction():return binary(conjunction,('||',))
    def ternary():
        value=disjunction()
        if peek()=='?':
            take('?');a=ternary();take(':');b=ternary();return '('+value+'!=0.0?'+a+':'+b+')'
        return value
    result=ternary()
    while peek()==';':
        take(';')
        if peek():result=ternary()
    if peek():raise ValueError('Trailing GPU MoLang tokens')
    return result


def shader(config,names):
    queries=config['queries']
    if len(queries)!=3:raise ValueError('Procedural protocol requires exactly three bounded queries')
    if len({q['name'] for q in queries})!=3:raise ValueError('Duplicate query names')
    out=['vec3 wseeQueries(ivec3 codes){vec3 result;']
    for i,q in enumerate(queries):
        lo,hi,default=(float(q[k]) for k in ('min','max','default'))
        if not all(math.isfinite(v) for v in (lo,hi,default)) or not lo<default<hi:raise ValueError('Query needs finite min < default < max')
        out.append(f'result[{i}]=codes[{i}]<=512?{default!r}+float(512-codes[{i}])/512.0*({lo-default!r}):{default!r}+float(codes[{i}]-512)/511.0*({hi-default!r});')
    out.append('return result;}')
    out.append('void wseeProcedural(int bone,float animTime,vec3 queries,inout WseeLocal pose){')
    for field in ('rotations','positions','scales'):
        for bone,values in config.get(field,{}).items():
            if bone not in names or len(values)!=3:raise ValueError('Invalid procedural bone/channel')
            xyz=','.join(expression(v,[q['name'] for q in queries]) for v in values)
            operation={'rotations':f'pose.rotation+=vec3({xyz})*vec3(-0.01745329238474369,-0.01745329238474369,0.01745329238474369)',
                       'positions':f'pose.position+=vec3({xyz})*vec3(-0.0625,0.0625,0.0625)',
                       'scales':f'pose.scale*=vec3({xyz})'}[field]
            out.append(f'if(bone=={names.index(bone)}){operation};')
    out.append('}')
    return '\n'.join(out)
