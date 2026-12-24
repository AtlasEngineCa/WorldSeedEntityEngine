import copy,unittest
from gpu_molang import expression,shader,DEFAULT

class GpuMolangTest(unittest.TestCase):
    def test_bounded_query_and_degree_trig_compile(self):
        result=expression('query.head_yaw * math.sin(q.anim_time * 180)', ['head_yaw'])
        self.assertIn('queries[0]',result)
        self.assertIn('sin(radians(',result)
        self.assertIn('animTime',result)

    def test_unknown_or_unbounded_operations_fail_closed(self):
        for source in ('query.missing','math.random(0,1)','foo()','1 garbage','math.sin(1,2)'):
            with self.subTest(source=source),self.assertRaises((ValueError,SyntaxError)):
                expression(source,['head_yaw'])

    def test_runtime_control_flow_and_safe_division_compile(self):
        for source in ('query.life_time','1/query.head_yaw','1/0','1; 2','!q.head_yaw ? math.round(-1.5) : math.mod(-5,2)','q.head_yaw>0 && true ? math.lerp(1,3,.5) : math.pi'):
            self.assertTrue(expression(source,['head_yaw']))

    def test_query_bounds_and_bone_bindings_are_required(self):
        names=list(DEFAULT['rotations'])
        self.assertIn('wseeProcedural',shader(DEFAULT,names))
        broken=copy.deepcopy(DEFAULT);broken['queries'][0]['default']=broken['queries'][0]['min']
        with self.assertRaises(ValueError):shader(broken,names)
        with self.assertRaises(ValueError):shader(DEFAULT,[])
